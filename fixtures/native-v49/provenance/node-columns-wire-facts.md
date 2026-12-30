# Native wire facts for node-column scans (verified at git tag v0.22.1 of ladybug/ and the fixture corpus)

All values little-endian, no alignment. These facts extend `catalog-and-metadata-wire-facts.md`
with everything the node-column scan needs. Every layout claim was read at tag `v0.22.1` (commit
`9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/` checkout; paths are relative to
`ladybug/` and line numbers are at `v0.22.1`. The codec files (`compression.cpp`, `compression.h`,
`bitpacking_utils.*`, `float_compression.*`) and `dictionary_chunk.cpp` are byte-identical between
`v0.21.1` and `v0.22.1`. Other sources: `tools/generate-node-scan-fixtures.py` (whose embedded
decoder cross-checks every decoded fixture value against captured oracle output) and
`tools/node-scan-reference-decoder.py` (segment-byte decoder).

## Codec wire layout (`src/storage/compression/compression.cpp`, `bitpacking_utils.cpp`)

- Codes (`src/include/storage/compression/compression.h:115-121`): UNCOMPRESSED=0,
  INTEGER_BITPACKING=1, BOOLEAN_BITPACKING=2, CONSTANT=3, ALP=4.
- Integer bit-packing is the fastpfor layout: 32-value chunks (`compression.h:359`
  `CHUNK_SIZE = 32`); values packed LSB-first over little-endian 32-bit fields (`CompressedType =
  uint32_t` for physical types of 4+ bytes, `uint8_t` for 1-byte types,
  `src/include/storage/compression/bitpacking_utils.h:12-13`). A chunk's region is
  `bitWidth*32/8` bytes; chunk k of a page starts at byte `k*bitWidth*32/8` within the page
  (`compression.h:409`).
- Unpacking: value i of a chunk occupies bits `[i*bitWidth, (i+1)*bitWidth)`; spanning fields
  shift and OR; the result is masked to bitWidth, then sign-extended when `hasNegative`, then
  the frame-of-reference offset is added (`BitpackingUtils::unpackSingle`,
  `src/storage/compression/bitpacking_utils.cpp:12-45`; `getValues` in `compression.cpp`).
- FoR derivation (`IntegerBitpacking<T>::getPackingInfo`, `compression.cpp:600-654`) from the
  segment statistics, with 64-bit wrapping exactly like the native signed subtraction:
  - all positive (`min > 0 && max > 0`) and `bitWidth((U)(max-min)) < bitWidth(max)`: offset=min,
    bitWidth=bitWidth(max-min), hasNegative=false (`:621-625`);
  - all negative and `bitWidth((U)(min-max)) < bitWidth(max)`: offset=(U)max,
    bitWidth=bitWidth(min-max)+1, hasNegative=true (`:626-634`);
  - mixed (`min < 0`): bitWidth=bitWidth(max(|min|,|max|))+1, hasNegative=true, offset=0 (`:635-639`);
  - otherwise: bitWidth=bitWidth(max(|min|,|max|)), hasNegative=false, offset=0 (`:640-644`).
- Values per page (`CompressionMetadata::numValues`, `compression.cpp:347-410`): uncompressed
  `pageSize/valueWidth` (`Uncompressed::numValues`, `:479`); boolean `pageSize*8`
  (`compression.h:432`); integer bit-packing `pageSize*8/bitWidth` (`compression.h:371-379`;
  bitWidth 0 = unlimited, i.e. zero pages); constant unlimited (`compression.cpp:349-351`, zero
  pages). Pages restart the bit stream at a value boundary; page tails stay unused.
- Page tails and unused pages of a chunk's allocated range: the compressed flush zero-fills the
  tail of each written page and every unused allocated page
  (`src/storage/table/compression_flush_buffer.cpp:57-59`, `:66-72`; already so at `v0.21.1`).
  New at `v0.22.1`, writer only: the uncompressed flush (`:22-34`) and the ALP float flush
  (`:152-158`) also zero-fill the rest of the allocated page range. The bytes stay outside every
  decoded value; readers never interpret them. Regenerated fixture hashes differ because of it.
- Zero-page constant segments: `startPageIdx = INVALID_PAGE_IDX`, `numPages = 0`; the constant
  value is the statistics minimum (`metadata.min`). Zero-width integer bit-packing (min==max)
  would occupy no pages, but the compressor selects CONSTANT first, so it does not occur on disk.
- Boolean bodies (BOOL physical) always store one bit per value LSB-first inside little-endian
  64-bit words (native `NullMask` order, `src/include/common/null_mask.h:77-79`) regardless of the
  chunk-level compression flag; their metadata codec is BOOLEAN_BITPACKING (or CONSTANT for
  all-equal columns).
- Null side-chunks: a BOOL body where bit 1 means NULL (native NullMask polarity, `null_mask.h:117-119`).
  Readers must invert once into Arrow polarity (bit 1 = valid). Null chunk metadata serializes
  ONLY its ColumnChunkMetadata (no type frame, no flags; `src/storage/table/column_chunk_data.cpp:859-863`).
- Struct columns: at `v0.22.1` a null struct value also nulls every field
  (`src/common/vector/value_vector.cpp:501-502`), so writers persist real null chunks for the
  fields of a struct row that is null (`catalog/typed-decl-db`, column `s`). Readers still apply
  the struct's own null bit to its fields, because "Files may hold non-null field values under a
  null struct" (`src/storage/table/struct_column.cpp:68`). The chunk layout is unchanged.

## String dictionary (`src/storage/table/dictionary_chunk.cpp`)

- Per chunk: a `uint32` index chunk (one entry per row; `string_index_t`,
  `src/include/storage/table/dictionary_chunk.h:18`), a `uint64` cumulative-offset chunk
  (`string_offset_t`, `:17`; one entry per dictionary string, NOT one per row), and a `uint8` byte
  chunk whose `numValues` counts BYTES. The byte chunk is UNCOMPRESSED unless all its bytes are
  equal: `GetCompressionMetadata::operator()` (`src/storage/compression/column_chunk_metadata.cpp:61`)
  picks CONSTANT whenever min == max for any physical type, so a byte chunk of one repeated byte
  (a single-letter key, `'Y'` flags, runs of one letter; an empty dictionary included) is CONSTANT
  with its byte count as `numValues`, no pages (start page `INVALID_PAGE_IDX`), and the byte as the
  first byte of its min and max. Fixture: `node-scan/constant-dictionary-db` (manifest
  `chunkFacts`; LadybugDB issue 692).
- String range for index i (`DictionaryChunk::getStringRange`, `dictionary_chunk.cpp:47-60`):
  `[offset[i], i+1 < numOffsets ? offset[i+1] : dataNumValues)` - the last string's end offset is
  the dictionary data length, not an offset-table entry.
- Offsets must validate monotonic and within the data buffer before views form
  (`DictionaryChunk::validateStringRange`, `:62-69`).

## Multi-segment string chunks

- Serialized shape: `ColumnChunk::serialize` (`src/storage/table/column_chunk.cpp:208-215`) writes
  `enable_compression`, a `u64` segment count, then one `ColumnChunkData` per segment. For a string
  column every segment is a complete `StringChunkData` (`src/storage/table/string_chunk_data.cpp:292-298`):
  its own base chunk (null side-chunk, zero value pages), its own index sub-chunk, and its own
  `DictionaryChunk` with an offset and a data sub-chunk (`dictionary_chunk.cpp:149-154`).
- Per-segment dictionaries with segment-local indexes: `ColumnChunkData::split`
  (`src/storage/table/column_chunk_data.cpp:1156-`) fills each new segment through
  `StringChunkData::append` (`string_chunk_data.cpp:90-104`) →
  `appendStringColumnChunk` (`:210-222`) → `setValueFromString` (`:224-227`) →
  `DictionaryChunk::appendString` (`dictionary_chunk.cpp:71-91`). Every segment therefore builds
  its dictionary from scratch and deduplicates within itself only; its index values address its
  own offset table, starting at 0. Null rows write index 0 (`string_chunk_data.cpp:216-218`).
  Readers must resolve a segment's index values only through that segment's dictionary, at
  segment-relative row positions.
- Size rule: `shouldSplit` is `numValues > 1 && getSizeOnDisk() > max(getMinimumSizeOnDisk(),
  MAX_SEGMENT_SIZE)` (`src/include/storage/table/column_chunk_data.h:243-248`), with
  MAX_SEGMENT_SIZE = 2^18 = 262,144 bytes (`CMakeLists.txt:187-189`,
  `cmake/templates/system_config.h.in:58-59`). A string chunk's size sums its null pages, index
  pages, offset pages, and data pages (`StringChunkData::getSizeOnDisk`,
  `string_chunk_data.cpp:270-274`). `split` grows segments in 64-row batches and shrinks an
  oversized one to a batch boundary (`column_chunk_data.cpp:1196-1237`); segments may still
  exceed the limit (FIXME at `:1157-1159`). Readers rely on neither the batch size nor the limit.
- Write paths that split: `InMemChunkedNodeGroup::flushInternal`
  (`src/storage/table/chunked_node_group.cpp:577-601`, `split(true)` at `:584-585`), used when
  `COPY` fills an empty node group and flushes it directly
  (`node_group_collection.cpp:132-144`); and the out-of-place checkpoint rewrite
  `Column::checkpointColumnChunkOutOfPlace` (`src/storage/table/column.cpp:484-518`, `split()` at
  `:507`), reached from `Column::checkpointSegment` (`:543-574`) when the segment cannot be
  rewritten in place. Size alone does not decide: `node-scan/scan-db` `person.s`, loaded with
  `CREATE` in two sessions, keeps 85 dictionary data pages in one segment.
- Fixture fact: `node-scan/scan-multi-segment-string-db` (manifest entry of the same name) holds
  table `ms` (114,688 rows, single-threaded `COPY` + `CHECKPOINT`) whose `s` chunk has three
  segments of 56,768, 56,768, and 1,152 values; every segment's index sub-chunk declares exactly
  its segment's value count, and each segment's dictionary is built on its own (56,046, 56,010, and
  1,140 entries). Rows split at about 51-57K per segment on this path whatever the value length;
  smaller shapes (2,048 × 200 bytes, 32,768 × 32 bytes, 49,152 × 16 bytes) stay one segment.

## Scan geometry (`src/storage/table/node_group.cpp`, `chunked_node_group.cpp`, `node_table.cpp`)

- One checkpointed chunked group per node group: `NodeGroup::serialize` asserts
  `chunkedGroups.getNumGroups() == 1` (`node_group.cpp:780`). The checkpointed chunked group holds
  the whole node group's rows (up to NODE_GROUP_SIZE = 131,072), normally with `startRowIdx = 0`;
  the 2,048-row CHUNKED_NODE_GROUP_CAPACITY bounds in-memory chunked groups before checkpoint, not
  the checkpointed on-disk shape.
- Deleted prefix: a checkpoint of a node group whose rows are all deleted (and that no open reader
  needs) flushes an empty chunked group whose `startRowIdx` is the group's old row count
  (`NodeGroup::checkpoint`, `node_group.cpp:497-525`; `ChunkedNodeGroup::flushEmpty`,
  `chunked_node_group.cpp:617-628`). Later inserts append to that group, so the next checkpoint
  writes it with the same `startRowIdx` and the new rows only. Rows `[0, startRowIdx)` are deleted
  offsets: `NodeGroup::scanInternal` returns them without scanning (`node_group.cpp:325-330`),
  `findChunkedGroupIdxFromRowIdxNoLock` finds no chunked group for them (`:837`), and the table
  cardinality and node offsets still count them (new rows take offsets from `startRowIdx`).
  Fixture: `node-scan/deleted-prefix-db` (`N` starts at row 5,000 with 3,000 rows; `D` at row 100
  with none; LadybugDB issue 1085). Column chunks split into segments of at most MAX_SEGMENT_SIZE
  (2^18 bytes; `cmake/templates/system_config.h.in:58-59`, default log2 18 at `CMakeLists.txt:187-189`)
  each with their own statistics and null side-chunk.
- Morsels: `NodeGroup::scan` (`node_group.cpp:212-277`) clamps to
  `min(chunkedGroup.rows - rowIdx, DEFAULT_VECTOR_CAPACITY)` (`:236-237`) and honors
  sub-node-group scan ranges (`:242-249`); a morsel never crosses a chunked group.
- Scan order per chunked group (`ChunkedNodeGroup::scan`, `chunked_node_group.cpp:358`): the
  chunk-level zone map on merged statistics can skip before any page read (`:362-365`); committed
  visibility builds the anchor selection (`VersionInfo::getSelVectorToScan`, `:367-372`;
  `version_info.cpp:673`); columns decode under that selection. An enabled SemiMask is checked
  twice: the cheap `range(start, end)` pre-check in `NodeGroup::scan` before column I/O
  (`node_group.cpp:250-265`); inside `ChunkedNodeGroup::scan`, before the columns are read when
  the mask keeps a sparse part of the batch and after them otherwise (`chunked_node_group.cpp:374-388`);
  both use `NodeTable::applySemiMaskFilter` (`node_table.cpp:1254-1263`). At `v0.22.1`,
  `ChunkedNodeGroup::scan` may also read the predicate columns first and filter the selection
  before reading the other columns (`chunked_node_group.cpp:408-430`); the FILTER operator still
  evaluates the whole predicate.
- Zone-map check semantics (`checkZoneMapSwitch`, `src/storage/predicate/constant_predicate.cpp:25-69`):
  EQUALS skips when the constant is outside [min,max]; NOT_EQUALS skips when constant == min == max;
  GT skips when constant >= max; GTE when constant > max; LT when constant <= min; LTE when
  constant < min. A missing min or max never skips (`:29`). String statistics never drive
  skipping. At `v0.22.1` a predicate on `CAST(column)` is pushed to the zone map only when the
  cast keeps the stats slot: same type, integer widening up to 64 bits, or FLOAT to DOUBLE
  (`castKeepsStats`, `src/storage/predicate/column_predicate.cpp:68-90`, used at `:92-101`).
- The node-internal-ID column is not stored; node IDs synthesize from
  `nodeGroupIdx * NODE_GROUP_SIZE + rowIdx` (`StorageUtils::getStartOffsetOfNodeGroup`,
  `src/include/storage/storage_utils.h:58-59`) plus the table id.

## Version info (`src/storage/table/version_info.cpp`)

- Serialized per 2048-row vector (`VectorVersionInfo::serialize`, `:510-555`): insertionStatus
  (NO_INSERTED=0, CHECK_VERSION=1, ALWAYS_INSERTED=2; `:17`) and deletionStatus (NO_DELETED=0,
  CHECK_VERSION=1; `:20`); CHECK_VERSION deletion writes `sameDeletionVersion` and, when it is
  INVALID_TRANSACTION (u64max), a full `uint64[2048]` per-slot array (`:539-549`) where
  INVALID_TRANSACTION marks a not-deleted row.
- Insertion status as written at `v0.22.1`: an in-memory CHECK_VERSION insertion is written as
  ALWAYS_INSERTED (`:519-526`), so a v49 file carries only NO_INSERTED/ALWAYS_INSERTED, and the
  native reader asserts exactly those two (`:562-563`). A CHECK_VERSION insertion cannot be
  evaluated from a clean file; Ladybug4j rejects it.
- Deleted slots as written at `v0.22.1`: `sameDeletionVersion` and every per-slot entry pass
  through `collapseCommittedDelete` (`:496-507`, applied at `:540` and `:545-547`). A committed
  deletion timestamp (any value below `START_TRANSACTION_ID = 2^63`,
  `src/include/transaction/transaction.h:89-90`) is written as 0, the always-deleted marker;
  INVALID_TRANSACTION passes through as the not-deleted marker. A deleted slot of a v49 file
  therefore holds 0 regardless of which transaction deleted it. (At `v0.21.1` the slot held the
  deleting commit timestamp, which was 0 only for deletes committed by the checkpoint transaction.)
  The layout is unchanged.
- Fixture fact: checkpointed deletes serialize the per-slot array (`sameDeletionVersion` stays
  INVALID_TRANSACTION) and every deleted slot holds `0` (`node-scan/scan-deletes-db`, table `dl`:
  19 deleted slots in vector 0 among others).
- Visibility at the latest committed snapshot: a row is deleted iff its deletion version differs
  from INVALID_TRANSACTION. That rule reads both the v49 value 0 and any committed timestamp as
  deleted.

## Fixture verification

- `tools/node-scan-reference-decoder.py` decodes all 21 fixture segments of the node-scan corpus
  (`node-scan/scan-db`, `node-scan/scan-multi-group-db`, `node-scan/scan-deletes-db`,
  `node-scan/scan-multi-segment-string-db`) through the algorithms above, and decodes the
  multi-segment string column through each segment's own dictionary to reproduce its manifest
  checksum; the generator additionally cross-checks every decoded value against captured oracle
  output.
- The Java `Codecs` implementations pass the same fixtures differentially
  (`NodeScanFixtureDifferentialTest`): full and partial projections, nulls, checkpointed
  deletes, every required codec, byte-exact strings, and DATE day counts.
- No fixture triggered ALP or any codec outside the required set (manifest
  `node-scan/node-scan-manifest.json`, `unexpectedCodecs: []`).
- Every node-scan database carries the `hasMinMax` column statistics of storage version 49
  (manifest `databases.*.tables.*.columnStats`); see `catalog-and-metadata-wire-facts.md`.
