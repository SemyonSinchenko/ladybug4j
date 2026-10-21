# Native wire facts for stage 07 (verified against git tag v0.21.1 of ladybug/ and the fixture corpus)

All values little-endian, no alignment. These facts extend the stage-06 notes
(`openspec/changes/archive/2026-10-19-06-read-catalog-and-metadata/native-wire-facts.md`)
with everything the node-column scan needed to confirm. Sources: `git show v0.21.1:<path>`
for every layout claim, `tools/generate-node-scan-fixtures.py` (whose embedded decoder
cross-checks every decoded fixture value against captured oracle output), and
`tools/node-scan-reference-decoder.py` (segment-byte decoder).

## Codec wire layout (src/storage/compression/compression.cpp, bitpacking_utils.cpp)

- Codes: UNCOMPRESSED=0, INTEGER_BITPACKING=1, BOOLEAN_BITPACKING=2, CONSTANT=3, ALP=4.
- Integer bit-packing is the fastpfor layout: 32-value chunks; values packed LSB-first over
  little-endian 32-bit fields (`CompressedType = uint32_t` for physical types of 4+ bytes,
  `uint8_t` for 1-byte types). A chunk's region is `bitWidth*32/8` bytes; chunk k of a page
  starts at byte `k*bitWidth*32/8` within the page.
- Unpacking: value i of a chunk occupies bits `[i*bitWidth, (i+1)*bitWidth)`; spanning fields
  shift and OR; the result is masked to bitWidth, then sign-extended when `hasNegative`, then
  the frame-of-reference offset is added (`BitpackingUtils::unpackSingle`, `getValues`).
- FoR derivation (`IntegerBitpacking<T>::getPackingInfo`) from the segment statistics, with
  64-bit wrapping exactly like the native signed subtraction:
  - all positive and `bitWidth((U)(max-min)) < bitWidth(max)`: offset=min, bitWidth=bitWidth(max-min),
    hasNegative=false;
  - all negative and `bitWidth((U)(min-max)) < bitWidth(max)`: offset=(U)max,
    bitWidth=bitWidth(min-max)+1, hasNegative=true;
  - mixed (`min < 0`): bitWidth=bitWidth(max(|min|,|max|))+1, hasNegative=true, offset=0;
  - otherwise: bitWidth=bitWidth(max(|min|,|max|)), hasNegative=false, offset=0.
- Values per page (`CompressionMetadata::numValues`): uncompressed `pageSize/valueWidth`;
  boolean `pageSize*8`; integer bit-packing `pageSize*8/bitWidth` (bitWidth 0 = unlimited,
  i.e. zero pages); constant unlimited (zero pages). Pages restart the bit stream at a value
  boundary; page tails stay unused (the compressor pads to the page).
- Zero-page constant segments: `startPageIdx = INVALID_PAGE_IDX`, `numPages = 0`; the constant
  value is the statistics minimum (`metadata.min`). Zero-width integer bit-packing (min==max)
  would occupy no pages, but the compressor selects CONSTANT first, so it does not occur on disk.
- Boolean bodies (BOOL physical) always store one bit per value LSB-first inside little-endian
  64-bit words (native `NullMask` order) regardless of the chunk-level compression flag; their
  metadata codec is BOOLEAN_BITPACKING (or CONSTANT for all-equal columns).
- Null side-chunks: a BOOL body where bit 1 means NULL (native NullMask polarity). Readers must
  invert once into Arrow polarity (bit 1 = valid). Null chunk metadata serializes ONLY its
  ColumnChunkMetadata (no type frame, no flags) - stage-06 fact, reconfirmed.

## String dictionary (src/storage/table/dictionary_chunk.cpp)

- Per chunk: a `uint32` index chunk (one entry per row), a `uint64` cumulative-offset chunk (one
  entry per dictionary string, NOT one per row), and a `uint8` byte chunk whose `numValues`
  counts BYTES (always UNCOMPRESSED).
- String range for index i: `[offset[i], i+1 < numOffsets ? offset[i+1] : dataNumValues)` - the
  last string's end offset is the dictionary data length, not an offset-table entry.
- Offsets must validate monotonic and within the data buffer before views form
  (`DictionaryChunk::validateStringRange`).

## Scan geometry (src/storage/table/node_group.cpp, node_table.cpp, column_reader_writer.cpp)

- One checkpointed chunked group per node group: `NodeGroup::serialize` asserts
  `chunkedGroups.getNumGroups() == 1`. The checkpointed chunked group holds the whole node
  group's rows (up to NODE_GROUP_SIZE = 131,072) with `startRowIdx = 0`; the 2,048-row
  CHUNKED_NODE_GROUP_CAPACITY bounds in-memory chunked groups before checkpoint, not the
  checkpointed on-disk shape. Column chunks split into segments of at most MAX_SEGMENT_SIZE
  (2^18 bytes) each with their own statistics and null side-chunk.
- Morsels: `NodeGroup::scan` clamps to `min(chunkedGroup.rows - rowIdx, DEFAULT_VECTOR_CAPACITY)`
  and honors sub-node-group scan ranges; a morsel never crosses a chunked group.
- Scan order per chunked group (`ChunkedNodeGroup::scan`): chunk-level zone map on merged
  statistics can skip before any page read; committed visibility builds the anchor selection
  (`VersionInfo::getSelVectorToScan`); only surviving rows decode columns; an enabled SemiMask
  checks twice - the cheap `range(start, end)` pre-check in `NodeGroup::scan` before column I/O,
  and the intersection after the scan (`NodeTable::applySemiMaskFilter`).
- Zone-map check semantics (`ColumnConstantPredicate::checkZoneMap`): EQUALS skips when the
  constant is outside [min,max]; NOT_EQUALS skips when constant == min == max; GT skips when
  constant >= max; GTE when constant > max; LT when constant <= min; LTE when constant < min.
  String statistics never drive skipping.
- The node-internal-ID column is not stored; node IDs synthesize from
  `nodeGroupIdx * NODE_GROUP_SIZE + rowIdx` plus the table id.

## Version info (src/storage/table/version_info.cpp)

- Serialized per 2048-row vector: insertionStatus (NO_INSERTED=0, CHECK_VERSION=1,
  ALWAYS_INSERTED=2) and deletionStatus (NO_DELETED=0, CHECK_VERSION=1); CHECK_VERSION deletion
  writes `sameDeletionVersion` and, when it is INVALID_TRANSACTION (u64max), a full
  `uint64[2048]` per-slot array where INVALID_TRANSACTION marks a not-deleted row.
- Checkpointed files carry only NO_INSERTED/ALWAYS_INSERTED insertion statuses; CHECK_VERSION
  insertion never serializes with a version array and cannot be evaluated from a clean file.
- Fixture fact: checkpointed deletes ALWAYS serialize the per-slot array in v0.21.1
  (sameDeletionVersion stays INVALID_TRANSACTION; the deleting transaction stamps every deleted
  slot with its commit timestamp, 0 for the checkpoint transaction). Visibility at the latest
  committed snapshot: a row is deleted iff its deletion version differs from INVALID_TRANSACTION.

## Fixture verification

- `tools/node-scan-reference-decoder.py` decodes all 17 fixture segments of the stage-07 corpus
  (scan-db, scan-multi-group-db, scan-deletes-db) through the algorithms above; the generator
  additionally cross-checks every decoded value against captured oracle output.
- The Java `Codecs` implementations pass the same fixtures differentially
  (`NodeScanFixtureDifferentialTest`): full and partial projections, nulls, checkpointed
  deletes, every required codec, byte-exact strings, and DATE day counts.
- No benchmark fixture triggered ALP or any codec outside the required set
  (manifest `unexpectedCodecs: []`).
