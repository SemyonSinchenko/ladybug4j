# Native wire facts for directional CSR reads (verified at git tag v0.22.1 of ladybug/)

All values little-endian, no alignment. These facts extend `catalog-and-metadata-wire-facts.md`
and `node-columns-wire-facts.md` with what directional CSR reads need. Every claim was read at tag
`v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/` checkout; paths are
relative to `ladybug/` and line numbers are at `v0.22.1`. The CSR header serialization, the
persistent `ChunkedCSRHeader` accessors, `RelTable::serialize`, and `RelTableData::serialize` are
unchanged from `v0.21.1`. `v0.22.1` adds scan-only state to the in-memory header
(`InMemChunkedCSRHeader` `indexBase`, `headerLimit`, `decodedRanges`; `csr_chunked_node_group.cpp:401-419`)
that is never serialized.

Sources:
- `cmake/templates/system_config.h.in` (geometry constants; the built header substitutes the
  configured log2 values, which are 17 and 12 for the pinned release, `CMakeLists.txt:169-185`).
- `src/include/common/constants.h` (`StorageConstants::PACKED_CSR_DENSITY`) and
  `src/include/common/enums/rel_direction.h` (`RelDataDirection`).
- `src/storage/table/csr_chunked_node_group.cpp` and its header (header semantics, gaps,
  serialization frame).
- `src/storage/table/csr_node_group.cpp` and its header (scan order/packing, checkpoint compaction).
- `src/storage/table/rel_table.cpp` and `src/catalog/catalog_entry/rel_group_catalog_entry.cpp`
  (direction serialization, bound-node sorting).
- `src/storage/table/rel_table_data.cpp` and `src/storage/table/column.cpp` (relationship columns,
  internal-ID bodies).

## Geometry

- Page size 4096, `DEFAULT_VECTOR_CAPACITY` 2048, `NODE_GROUP_SIZE` `1 << 17` = 131,072,
  `CSR_LEAF_REGION_SIZE_LOG2 = min(10, NODE_GROUP_SIZE_LOG2 - 1)` = 10
  (`system_config.h.in:47-53`), so `CSR_LEAF_REGION_SIZE` = 1024 and a node group has 128 leaf
  regions (`src/include/storage/table/csr_chunked_node_group.h:48`).
- `PACKED_CSR_DENSITY = 0.8`; `LEAF_HIGH_CSR_DENSITY = 1.0` (`constants.h:80-81`); density
  tuning is checkpoint-only.
- Checkpointed CSR data rows are NOT bounded by `NODE_GROUP_SIZE`: only the header has one value
  per node slot (at most 131,072). The relationship data chunked group may hold more rows than a
  node group through many segments; the node-table row cap does not apply.

## CSR header

- `ChunkedCSRHeader` holds two `UINT64` columns, `offset` and `length`, each with capacity
  `NODE_GROUP_SIZE` (but a checkpointed header may declare fewer values). Neither column has a
  null side-chunk (`csr_chunked_node_group.cpp:64-70`, last constructor argument `false`). Header
  codecs are the ordinary column codecs; boolean/ALP header codecs are not produced and are rejected.
- `getStartCSROffset(node)` = `0` when `node == 0` or the header is empty, otherwise
  `offset[node - 1]`, clamped to `offset[numValues - 1]` for nodes past the header
  (`csr_chunked_node_group.cpp:72-83`).
- `getEndCSROffset(node)` = `offset[node]`, clamped to `offset[numValues - 1]` for nodes past the
  header; `0` when the header is empty (`:85-96`).
- `getCSRLength(node)` = `length[node]` for `node < numValues`, else `0` (`:98-101`).
- `gap(node) = end(node) - start(node) - length(node)` (`getGapSize`, `:103-105`). Gaps are only
  produced at the last node of each CSR leaf region: after a region the writer advances the next
  region's start by `ceil(lengthSum / 0.8) - lengthSum` rows (`populateStartCSROffsetsFromLength`,
  `:126-151`; `computeGapFromLength`, `:205-207`), and then rewrites the region's last node offset
  to the padded region end (`finalizeCSRRegionEndOffsets`, `:162-172`). Gap rows are never
  reachable through `[start, start + length)`. (The `randomLookup` branches of the accessors are an
  in-memory scan mode and do not describe the stored header.)
- `sanityCheck()` (`:107-124`) requires equal offset/length value counts, `offset[0] >= length[0]`,
  and for `i >= 1`: `offset[i - 1] + length[i] <= offset[i]`. It does not separately demand
  monotonic offsets, but the inequality implies it for valid lengths; readers must still validate
  every addressed window with checked arithmetic because corrupt files can violate it.
- Nodes beyond the header's value count have start = end = the last offset and zero length, so they
  are empty adjacency lists.

## Serialization frame

`CSRNodeGroup::serialize` (`src/storage/table/csr_node_group.cpp:940-953`) writes, in order:

1. `u64 nodeGroupIdx`.
2. `bool enableCompression`.
3. `u8 format` (`REGULAR=0`, `CSR=1`; `src/include/storage/table/chunked_node_group.h:37`).
4. `bool hasCheckpointedData` (a persistent chunked group exists).
5. When present, `ChunkedCSRNodeGroup::serialize` (`csr_chunked_node_group.cpp:252-259`):
   - `ColumnChunk` csr header offset;
   - `ColumnChunk` csr header length;
   - `ChunkedNodeGroup::serialize` (`src/storage/table/chunked_node_group.cpp:689-701`):
     `u64 numChunks`, one `ColumnChunk` per relationship data column, `u64 startRowIdx`,
     `bool hasVersionInfo`, optional `VersionInfo`.

`ColumnChunk` and nested `ColumnChunkData` frames are exactly the layout of
`catalog-and-metadata-wire-facts.md`. The CSR header chunks are ordinary `ColumnChunk`s of `UINT64`;
they are not wrapped in a `ChunkedNodeGroup`.

## Directions

- `RelDataDirection` is `u8`: `FWD = 0`, `BWD = 1`, `INVALID = 255`
  (`src/include/common/enums/rel_direction.h:11`).
- The catalog's `storageDirection` (`ExtendDirection`: `FWD=0`, `BWD=1`, `BOTH=2`) maps to the
  materialized set: `FWD -> {FWD}`, `BWD -> {BWD}`, `BOTH -> {FWD, BWD}` in that order
  (`RelGroupCatalogEntry::getRelDataDirections`, `rel_group_catalog_entry.cpp:261-276`).
- `RelTable::serialize` (`rel_table.cpp:1184-1190`) writes `u64 nextRelOffset` and then only the
  `RelTableData` objects that exist, with no direction tag per record. The serializer order is
  `directedRelData`, built in `getRelDataDirections()` order (`rel_table.cpp:212-219`). A
  one-direction table therefore serializes ONE direction record. Deserialization consumes exactly
  `directedRelData.size()` records (`:1192-1199`). Fixture: `csr-scan/csr-direction-db`.
- A foreign/scan-function relationship group builds no `RelTableData` (`rel_table.cpp:210-212`):
  the serialized direction set is empty (only `nextRelOffset`). Its storage format is not the
  native CSR layout.
- `RelDirectionUtils::getNbrTableID(direction, src, dst)` is `dst` for `FWD` and `src` for `BWD`
  (`src/common/enums/rel_direction.cpp:32-43`). For a self-relationship the two collections still
  exist independently.

## Relationship data columns

- Column 0 is the implicit neighbor-ID column (`NBR_ID_COLUMN_ID = 0`); column 1 is the catalog
  `_ID` property (`REL_ID_COLUMN_ID = 1`; `src/include/storage/table/csr_node_group.h:204-205`).
  The rel group's `PropertyDefinitionCollection` starts at `nextColumnID = 1`
  (`src/include/catalog/catalog_entry/rel_group_catalog_entry.h:63`), and the binder inserts `_ID`
  as the first relationship property definition (`src/binder/bind/bind_ddl.cpp:593`), so `_ID`'s
  catalog column ID is 1 and user properties follow in property order.
- Columns 0 and 1 are `InternalIDColumn`s with logical `INTERNAL_ID` / physical 14
  (`rel_table_data.cpp:95-99`). Their on-disk body is one `u64` node/relationship offset per row,
  compressed as `UINT64` (`getDataTypeSizeInChunk(INTERNAL_ID) = sizeof(offset_t)`,
  `src/storage/compression/compression.cpp:119-121`; codec choice at
  `src/storage/table/column_chunk_data.cpp:118-121`); the two `u64`s of the in-memory
  `internalID_t` are NOT stored. The column carries one common table ID injected after decode:
  the neighbor table ID for column 0 and the relationship table ID for column 1
  (`rel_table_data.cpp:108-109`).
- `InternalIDColumn` requests no null side-column (`src/storage/table/column.cpp:93-97`,
  `requireNullColumn = false`).
- The other relationship columns are ordinary columns whose types come from the catalog; the
  neighbor and `_ID` columns are not user null-able.

## Scan order, packing, and cursor

- `RelTable::initScanState` (`rel_table.cpp:222-317`) copies the bound batch's selected positions,
  sorts them by the bound node offset read from the bound internal-ID vector when they are not
  already ascending (`:242-266`), and partitions them by `nodeGroupIdx = offset / NODE_GROUP_SIZE`
  (`:267-276`; a batch spanning several node groups is planned one group at a time from `:318`).
  When the sorted order differs from the input selection order, the sorted positions are cached and
  used as the bound selection (`:296-315`); the scan state's `nodeIDVector` selection keeps the
  caller's domain where possible.
- `CSRNodeGroupScanState::tryScanCachedTuplesPacked` (`csr_node_group.cpp:87-175`) walks the
  sorted bound parents in ascending offset order. It serves a parent's list `[start, start + length)`
  contiguously, skips zero-length parents (they get no parent entry, `:140-143`), and packs
  children until the output capacity (2,048) is reached (`:121-122`).
- The output selection is the packed child domain; `packedChildOffsets` starts at `0`, gets one
  entry per served parent (the running child count after that parent), and ends at the child count
  (`:96-98`, `:142`, `:172-173`). A single served parent is reported flat with a `{0, childCount}`
  slice; several served parents are reported unflat with one position per served parent and one
  slice per parent (`:164-170`).
- Duplicate bound node IDs at distinct selected positions are served once per occurrence.
- When a list is only partially served because the output is full, the parent cursor and the next
  relationship row are kept, so the following call resumes inside the same list before advancing to
  the next parent (`:144-148`).
- A non-empty batch does not span node groups: `RelTableScanState::scanNext`
  (`rel_table.cpp:159-195`) returns as soon as a group produces rows (`:181`), and the next call
  advances to the next group's positions (`startNextBoundNodeGroup`, `:165`).

## Checkpointed deletes and statistics

- A checkpoint recomputes each affected node's `length` by subtracting its persistent deletions
  (`collectOnDiskRegionChangesAndUpdateHeaderLength`, `csr_node_group.cpp:1575-1596`), then
  rebuilds start offsets with packed-density gaps and rewrites region-end offsets
  (`redistributeCSRRegions`, `:1199-1210`, or `populateRegionCSROffsets` per region, `:1152-1158`).
  Deleted rows therefore leave the declared list range; surviving rows are compacted toward the
  list start.
- When every tuple in a node group is deleted the persistent chunked group is dropped
  (`persistentChunkGroup = nullptr`, `:1170-1172`, serialized as `hasCheckpointedData = false`),
  which is a valid empty group with zero data rows.
- With no region changes the checkpoint resets version/update info on the persistent group
  (`:1135-1145`); new persistent groups are created from the old header/chunks with fresh version
  state (`:1179-1180`). A clean checkpointed file therefore normally carries no deletion version
  records for CSR data (`csr-scan/csr-deletes-db`: the raw header lengths already exclude the
  deleted relationships), but the reader still applies `CommittedVisibility` when records survive
  (synthesized tests cover this).
- Relationship `TableStats.cardinality` is written as `0` even for populated directions and more
  generally "is not always up-to-date" (`src/include/storage/stats/table_stats.h:75`). Every
  relationship-direction column statistic carries `hasMinMax = 0` in the fixture corpus
  (`csr-scan/csr-scan-manifest.json`, `statsColumnRanges` all null). Header lengths
  and data geometry govern reads; statistics never add or remove rows.
- Gaps after the last list in a leaf region are padding, not rows; scans address only
  `[start, start + length)`.
