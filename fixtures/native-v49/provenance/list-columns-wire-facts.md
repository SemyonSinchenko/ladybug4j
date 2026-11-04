# Native wire facts for LIST and ARRAY node columns (verified at git tag v0.22.1 of ladybug/ and the fixture corpus)

All values little-endian, no alignment. These facts extend `node-columns-wire-facts.md` (codecs,
null side-chunks, string dictionaries, segments) with the nested column layout that change 109
reads. Every source claim was read at tag `v0.22.1` (commit
`9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/` checkout; paths are relative to
`ladybug/` and line numbers are at `v0.22.1`. The demonstrating fixture is
`fixtures/native-v49/node-scan/scan-list-db` (manifest entry `databases.scan-list-db`, generator
`python3 tools/generate-node-scan-fixtures.py --database scan-list-db`, offline checker
`python3 tools/generate-node-scan-fixtures.py --check`, built by the released `lbug_cli` v0.22.1
recorded in the manifest's `oracle` block). The generator's embedded decoder decodes every LIST
and ARRAY column recursively from the shipped bytes and requires the result to equal the recipe
values after the native updates and every captured CLI row.

## Serialized chunk layout

- LIST and ARRAY share one chunk class and one column class: `ListChunkData` asserts physical
  type LIST or ARRAY (`src/storage/table/list_chunk_data.cpp:35-36`); flush, deserialize and
  value-buffer dispatch treat both alike (`src/storage/table/column.cpp:158-161`,
  `src/storage/table/column_chunk_data.cpp:715-718`, `:207-208`).
- Serialized order of one LIST/ARRAY `ColumnChunkData` (`ListChunkData::serialize`,
  `list_chunk_data.cpp:431-439`; `ColumnChunkData::serialize` for the parent part): the parent's
  LogicalType + ColumnChunkMetadata + enableCompression + hasNull (+ null metadata), then three
  complete child `ColumnChunkData` records in this order: **size**, **data**, **offset**.
- The parent always has a null side-chunk (`hasNullData = true`, `list_chunk_data.cpp:20-23`).
  Its own main metadata carries no pages: in the fixture every LIST/ARRAY parent main chunk is
  `UNCOMPRESSED` with `startPageIdx = 4294967295` and `numPages = 0`.
- size chunk: `UINT32`, no null side-chunk (`list_chunk_data.cpp:26-27`); offset chunk: `UINT64`,
  no null side-chunk (`:24-25`). Both use the ordinary integer codecs; the fixture records
  `INTEGER_BITPACKING` for every size and offset chunk at every level (manifest
  `listColumns.<col>.chunks[*].size/offset`, `sizeHasNullChunk = offsetHasNullChunk = false`).
- data chunk: a full `ColumnChunkData` of the child type, with its own null side-chunk, created
  with capacity 0 (`list_chunk_data.cpp:31-33`); it recurses for nested LIST/ARRAY children
  (fixture `lll`, `la`, `al`) and carries the dictionary sub-chunks for STRING children (fixture
  `ls`, `as2`). Compression of the data chunk is forced off only for ARRAY of FLOAT/DOUBLE
  (`ListColumn::disableCompressionOnData`, `src/storage/table/list_column.cpp:79-87`).
- Null polarity is the native one of `node-columns-wire-facts.md`: bit 1 = NULL in every null
  side-chunk, at every level. The fixture decode inverts nothing until Arrow polarity is needed;
  decoded NULL parents and NULL elements equal the recipe and the CLI captures.

## Range semantics

- The offset chunk stores **end** offsets into the data chunk of the same segment; the start is
  `end - size` (`ListChunkData::getListStartOffset/getListEndOffset/getListSize`,
  `list_chunk_data.cpp:70-93`; on the scan path `ListOffsetSizeInfo`, `list_column.cpp:23-44`, and
  `ListColumn::lookupInternal`, `:175-187`). Ranges are unsigned (`offset_t` = u64,
  `list_size_t` = u32).
- `ListChunkData` returns end 0 and size 0 for a NULL row (`list_chunk_data.cpp:79-93`), while the
  column scan path `ListOffsetSizeInfo` reads the stored values without a null test
  (`list_column.cpp:30-44`) and only skips the child copy for NULL rows on the gather path
  (`:214-226`, `:248-264`). The fixture stores size 0 and end = previous end for every NULL row
  of every column, including NULL ARRAY parents (their stored size is 0, not the declared size).
- Scan fast path versus gather path: `scanUnfiltered` (`list_column.cpp:189-227`) first writes
  output entries from the sizes, then calls `isOffsetSortedAscending` (`:46-57`), which starts
  from the first selected row's own start and requires each end to equal the running sum of
  sizes. When that holds it reads one contiguous child range `[start(first), end(last))`
  (`:204-213`); otherwise it reads each non-NULL row's range separately (`:214-226`).
  `scanFiltered` (`:229-265`) always reads per selected row. `ListColumn::scanSegment` into a
  chunk (`:118-173`) has the same two branches and then rewrites the offsets canonically with
  `resetOffset` (`list_chunk_data.cpp:354-362`). The consecutiveness test is relative to the
  first row's start, so a segment whose first start is not 0 still takes the fast path.
- An ARRAY column stores the same size and offset chunks as a LIST column; nothing in the
  storage layer checks the declared array size. In the fixture every non-NULL `a2`/`as2`/`al`
  row stores size 2 and every NULL row size 0, and the `a2` size chunk is `INTEGER_BITPACKING`.

## Segments and child domains

- A top-level column chunk splits into several on-disk segments when its size on disk exceeds
  `MAX_SEGMENT_SIZE` = 256 KiB (`ColumnChunkData::shouldSplit`,
  `src/include/storage/table/column_chunk_data.h:243-248`; `ColumnChunkData::split`,
  `src/storage/table/column_chunk_data.cpp:1156-1260`, which cuts at 64-row batches). Each
  segment of a LIST/ARRAY column is a complete `ListChunkData` with its own size, offset, null
  and data chunks; a segment's offsets index only into its own data chunk. Child chunks are never
  split separately (`list_column.cpp:409-433` passes `canSplitSegment = false` for size and
  offset; data splits only as part of its parent).
- Fixture: `li` (164,430 elements) splits into 3 segments of 1,472 / 1,280 / 248 rows with
  69,636 / 64,023 / 30,771 child values (`listColumns.li.childSegments = 3`); every other column
  has one segment. Each segment restarts its offsets at its own child domain (the first row of
  segments 1 and 2 starts at 0).

## What a checkpoint of updates does to ranges

- Updates of persisted rows are checkpointed per on-disk segment: `NodeGroup::
  scanCommittedUpdatesForColumn` (`src/storage/table/node_group.cpp:554-576`) and
  `LazySegmentScanner::applyCommittedUpdates` (`src/storage/table/lazy_segment_scanner.cpp:23-45`)
  materialize the **whole** segment that holds an updated row, so the checkpoint state of a LIST
  column always covers every row of that segment (`ColumnChunk::checkpoint`,
  `src/storage/table/column_chunk.cpp:287-330`).
- In-place path (`ListColumn::checkpointSegment`, `list_column.cpp:346-445`): allowed only when
  the existing data chunk pages can hold the appended values (`Column::canCheckpointInPlace` and
  `isEndOffsetOutOfPagesCapacity`, `src/storage/table/column.cpp:422-432`, `:520-541`). The rows'
  child values are appended after the persisted ones (`createListDataChunkCheckpointStates`,
  `list_column.cpp:307-344`, output offset starting at the old child count) and the new end
  offsets are `oldChildCount + running sum of sizes` (`:376-407`). Result: every row of the
  segment is shifted past a stale, unreferenced prefix `[0, oldChildCount)` of the data chunk;
  rows stay consecutive among themselves, but the first row's start is not 0.
- Out-of-place path (`Column::checkpointColumnChunkOutOfPlace`, `column.cpp:484-518`): the
  segment is rescanned (canonical offsets), the update chunk is written over it, which appends
  the rewritten lists at the end (`ListChunkData::write`, `list_chunk_data.cpp:311-334`), and then
  `ListChunkData::finalize` (`:364-406`) rewrites the chunk contiguously whenever its ranges are
  not consecutive and the child count is at least half the data capacity. Capacity grows exactly
  (`ColumnChunkData::resize`, `column_chunk_data.cpp:575-591`, after a `bit_ceil` resize in
  `list_column.cpp:153/161`), so with a whole-segment update state the child count always
  reaches half the capacity and the result is compacted and consecutive from 0.
- A LIST child of a LIST/ARRAY column has no data pages of its own, so `canCheckpointInPlace`
  on it reports the pages as exceeded and nested columns always take the out-of-place path.
- Fixture: the 25 SET statements in `recipe.updates` (longer, shorter, to empty, to NULL and
  from NULL, in both morsels) went out of place for `li`, `ls`, `lll`, `a2`, `la`, `al`: their
  ranges are consecutive from 0 after the update checkpoint, and the decoded values equal the
  updated recipe. `lb` (BOOL child, one `BOOLEAN_BITPACKING` page of 32,768 values holding 9,461
  values) went in place: its data chunk holds 18,923 values, row 0 spans [9461, 9466), and
  `listColumns.lb.nonconsecutiveRows = [0]` (start 9461 versus 0 before the first row). No
  v0.22.1 checkpoint path reachable from these statements produced interior nonconsecutive or
  decreasing end offsets in persisted data (`nonmonotonicEndRows` is empty for every column); a
  reader must still accept them, because the scan code above handles them and nothing on disk
  forbids them.
- The update checkpoint frees the pages of every segment rewritten out of place and the session-1
  catalog and metadata pages; those pages stay in the file with stale bytes and are listed by the
  page manager's free list (`FreeSpaceManager::serializeInternal`,
  `src/storage/free_space_manager.cpp:147-160`). Rebuilds differ there, so the fixture's
  `reproducibility.excludedByteRanges` lists every free range.

## Native behaviors observed while building the fixture

- Native accepts the declarations `INT64[]`, `STRING[]`, `BOOL[]`, `DATE[]`, `INT64[][]`,
  `INT64[2]`, `STRING[2]`, `INT64[2][]`, `INT64[][2]` and `INT32[]`; `CALL table_info('L')` renders
  those strings (capture `table-info-L`), which equal LogicalType::toString of the decoded
  catalog types.
- Native rejects an all-NULL literal for `INT64[][2]` (`[NULL,NULL]`, also under `CAST(... AS
  INT64[][2])`) with `Conversion exception: Unsupported casting function from INT64 to LIST.`;
  the recipe avoids that value.
- CLI CSV rendering: lists render as `[e1,e2,...]` with NULL elements and empty strings both
  rendered as nothing, BOOL as `True`/`False`, DATE as ISO dates; a top-level NULL renders as a
  quoted empty field. The rendering is therefore not injective (`[NULL]`, `['']` and `[]` all
  render `[]`); the byte-level decode, not the capture, distinguishes them.
- Read-only probes of the five test-time negatives (manifest `negatives[sourceDb=scan-list-db]`,
  field `oracle`): a size above its end offset (`list-size-exceeds-end`,
  `list-later-morsel-corruption`) and an end offset shifted to 2^63 or more
  (`list-offset-overflow`) crash the CLI with signal 11; an end offset beyond the child domain
  (`list-end-beyond-children`) and a stored ARRAY size of 3 inside the child domain
  (`array-wrong-size`) return a result without a diagnostic. Native performs no range
  validation; the reader must preflight these conditions itself.
