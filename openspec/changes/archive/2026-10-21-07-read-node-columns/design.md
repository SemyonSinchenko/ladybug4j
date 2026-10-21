# Design

## Context

Stages 01-06 deliver the pinned toolchain and oracle tooling, F0 header/page inspection, W0 WAL
inspection, the execution memory model (`common`: `ValueVector`, `DataChunk`, selection forms,
Arrow-polarity validity, lease/owner/scope model, copy accounting), and F1 catalog/metadata
decoding. `StorageMetadata` already publishes, per node table, the ID-sorted node groups, per
column `ColumnChunk` segments with `ColumnChunkMetadata` (page range, value count,
`CompressionMetadata` min/max/codec), string/list/struct child frames, `VersionInfoMetadata`
per-vector insertion/deletion status, and `TableStatsMetadata`. `catalog.LogicalTypeFrame`
identifies column types, and `common.compat.ser` carries the stage-04 value vocabulary for
`INT64`/`STRING`/`DATE` bodies. See `proposal.md` for motivation and
`specs/storage/native-node-scan/spec.md` for behavior.

Native facts confirmed against `git show v0.21.1:` during planning (implementation must
re-verify details the same way; the `ladybug/` working tree is on a newer commit):

- Geometry (default build): page size 4096, `DEFAULT_VECTOR_CAPACITY` 2048,
  `NODE_GROUP_SIZE` 131,072 (2^17), `CHUNKED_NODE_GROUP_CAPACITY` 2048, `MAX_SEGMENT_SIZE`
  2^18 bytes. One node group holds up to 64 chunked groups; a morsel spans at most one vector
  capacity and never crosses a chunked group (`NodeGroup::scan`, `ChunkedNodeGroup::scan`).
- Scan order per chunked group: chunk-level zone-map check on merged column statistics
  (`ColumnPredicateSet::checkZoneMap`) can skip the morsel before any page read; then committed
  visibility builds the anchor selection from per-2048-vector version records
  (`VersionInfo::getSelVectorToScan`); only surviving rows decode columns
  (`ColumnChunk::scan` -> `Column::scan` -> per-segment decompression). An enabled
  `SemiMask` is checked twice: a cheap range pre-check before column I/O and an intersection
  after the scan (`NodeTable::applySemiMaskFilter`).
- Codecs (`CompressionType`): `UNCOMPRESSED` 0, `INTEGER_BITPACKING` 1, `BOOLEAN_BITPACKING` 2,
  `CONSTANT` 3, `ALP` 4. Integer bit-packing is the fastpfor layout: 32-value chunks, per-chunk
  bit widths stored in-stream, frame-of-reference offset plus bit width taken from
  `CompressionMetadata` (`BitpackInfo`); boolean bit-packing is one bit per value
  (`dataSize * 8` values per page); constant segments occupy zero data pages
  (`startPageIdx = INVALID_PAGE_IDX`, stage-06 fixtures confirm); null side-chunks are separate
  boolean-bit-packed chunks whose polarity is inverted into Arrow validity at decode.
- String columns are dictionary-encoded per chunk: a `uint32` index chunk, a `uint64`
  cumulative-offset chunk, and a `uint8` byte chunk whose `numValues` counts bytes
  (`DictionaryChunk`); native validates offset ranges before forming views.
- The node-internal-ID column is not stored in the chunked group (stage-06 fixture fact); node
  IDs derive from group start offset plus row.

## Goals / Non-Goals

**Goals:**

- Read projected, visibility-aware, morsel-driven node columns of clean v0.21.1 files into the
  stage-05 execution layout, mirroring the native scan responsibility chain so stage 09 (CSR),
  stage 10 (indexes), and stage 16 (pipeline runtime) reuse the same states.
- Implement exactly the codec subset the benchmark fixtures need, with a reference decoder
  proving every wire-level fact before Java lands.
- Make skipping observable: zone-map, visibility, projection, and semi-mask decisions all show
  up as counters, proving unprojected and unmasked data is never decoded.

**Non-Goals:**

- No writes, local storage, transaction-local rows, update overlays, or checkpoint merging.
- No relationship/CSR row reads (stage 09) and no index-content reads (stage 10).
- No nested list/array/struct columns and no ALP unless a required fixture forces it.
- No concurrent morsel distribution across workers; scan states are single-worker this stage.
- No Java `String` materialization inside scans; byte-oriented views only.

## Decisions

### D1: Native-shaped scan surface inside `storage`

`storage` gains the native responsibility chain as small concrete classes: `NodeTable` (first
real `StorageTable` implementation) holding `NodeGroupCollection` -> `NodeGroup` ->
`ChunkedNodeGroup` -> per-physical-type `Column` scanners, plus the plain scan-state classes
(`NodeTableScanState`, `NodeGroupScanState`, per-column chunk states). A morsel is one output
`DataChunk` of at most 2,048 rows, bounded further by chunked-group row ranges and declared
group cardinality, matching `NodeGroup::scan`'s clamps. The internal-ID column is synthesized
from `(tableId, offset)` and costs no page reads.

Alternative considered: a flat "read these pages" utility without the native chain. Rejected:
stages 09/16 need the group/chunk state machine, and the repository's architecture invariants
keep native-shaped responsibilities first-class.

### D2: Page access, copies, and views

Segment reads pin `PageFile` page leases only for the duration of the segment read.
Fixed-width uncompressed data pages may back a `ValueVector` data region directly while the
lease is retained (little-endian, fixed width, read-only file, bounded range: every zero-copy
precondition holds). All other codecs decompress into reusable per-worker execution buffers
pooled per scan state. Validity is always materialized: null side-chunk bits invert once into
Arrow-polarity execution buffers. String dictionary bytes consolidate into one auxiliary buffer
per scanned chunk (values cross page boundaries; a contiguous byte view is the honest
representation), with the dictionary offsets validated monotonic and in-buffer first. Every
copy records its reason through the stage-05 copy accounting.

Alternative considered: zero-copy everywhere through page-sliced views. Rejected: packed,
dictionary, and null-polarity data cannot back execution views safely, and slicing every access
through views adds ceremony the counters would then have to unpick.

### D3: Codec set proven by a reference decoder

`Codec` implementations: `Uncompressed`, `Constant`, `IntegerBitpacking` (fastpfor 32-value
chunks; per-chunk bit widths read from the stream; FoR offset/bit width/signedness from
`CompressionMetadata`), `BooleanBitpacking` (one bit per value), and the null-mask decoder.
Values-per-page follow the native formulas (uncompressed: bytes-per-page over width; boolean:
`page * 8`; bit-packing: `page * 8 / bitWidth` with bit width 0 meaning unlimited/zero pages;
constant: zero pages). A checked-in Python reference decoder decodes each fixture segment and
its output pins the Java tests, exactly like the stage-06 decoder workflow. ALP stays a
descriptor plus the stable `UnsupportedFeatureException` unless a required fixture turns out to
need it, in which case it is implemented for that fixture and recorded in the manifest.
Unknown codec codes fail deterministically with the source location.

Alternative considered: implementing ALP preemptively. Rejected: no benchmark fixture needs it;
the placeholder policy prefers exact scope.

### D4: Visibility from committed version records only

Clean files carry committed state entirely in the checkpointed version info. Scan visibility
consumes the stage-06 `VersionInfoMetadata`: untracked vectors are fully visible;
`CHECK_VERSION` insertion/deletion statuses apply their version stamps; the per-slot deletion
version array that stage 06 consumed as opaque is decoded concretely now (the stage-06 record
gains the decoded array; internal API change, callers updated in the same change). Unknown
status codes fail deterministically. Local storage, update overlays, and anything requiring WAL
replay remain stable placeholders, so visibility is exact for the delivered scope.

Alternative considered: approximating visibility as "all rows visible" for clean files.
Rejected: deletes are checkpointed into version info, so the fixture corpus can and must prove
exact exclusion.

### D5: Selection pipeline mirrors native order

Per morsel: (1) chunk-level zone-map check on the merged min/max of the pushed predicates'
columns - a proven-false chunked group skips every page read and counts a skip; (2) committed
visibility builds the anchor selection; (3) per-segment min/max checks skip individual segments
of long chunks when a predicate proves them irrelevant; (4) columns decode for surviving rows;
(5) an enabled semi mask intersects twice like native - a cheap range pre-check that avoids
column I/O entirely, and the final intersection that keeps only masked rows. Pushed predicates
this stage are typed constant min/max/equality/null predicates (the native
`ColumnPredicateSet` shapes); expression evaluation stays in later stages.

### D6: Decode accounting

A `ScanMetrics` record per scan state counts pages read and skipped (by reason: zone map,
visibility-empty morsel, semi-mask empty range, projection), chunked groups and segments
skipped, bytes read, bytes decompressed, bytes copied (with reasons), values decoded, rows
dropped by visibility and by predicates, and morsels emitted. `FormatInspector.Report` gains a
`nodeScan` section rendering the scope, per-table codecs, and counters deterministically. The
counters are the acceptance instrument for "unprojected and metadata-skipped columns are not
decoded".

### D7: Validation and failure discipline

Open-time validation re-checks the scan-relevant metadata invariants before any page read:
group counts, chunked-group start row indexes, per-column chunk counts within a chunked group,
segment value counts summing to declared group rows, page ranges inside file geometry, and
declared cardinality versus group rows. Per-morsel guards cover offsets, codec metadata,
null lengths, and dictionary offsets before any row is published. Failures raise the
deterministic format diagnostics with table, column, group, and source page/offset, publish no
partial rows, and close leases (scope leak checks assert this on failure paths).

### D8: Fixtures and oracle comparison

Extend the stage-06 generator pattern with `tools/generate-node-scan-fixtures.py` driving the
released `lbug_cli` v0.21.1 asset (URL and SHA-256 recorded, per the native-oracle policy):

- `scan-db`: tables sized to multiple chunked groups (about 10,000 rows) exercising all four
  required codecs, nulls in each, `INT64`/`DATE`/`BOOL`/`STRING` columns, and strings whose
  dictionary data crosses pages.
- `scan-multi-group-db`: one table just past 131,072 rows so two node groups exist, minimal
  schema to bound size; the manifest records the measured size and the budget check.
- `scan-deletes-db`: checkpointed deletions in both chunked-group interiors and tails.
- Negative fixtures: deterministic byte mutations at recorded offsets (segment counts, codec
  code, dictionary offset, version status code).

Expected outputs are captured from the oracle CLI (`MATCH` reads over each table and projected
property, plus post-delete reads) and stored as manifest facts; the differential test compares
Java scans against them byte-for-byte for strings and value-exact for typed columns. All
native-fact verification consults `git show v0.21.1:`, never the newer working tree.

### D9: Support metadata and gates

`StorageTable`, `NodeGroup`, `Codec`, and the new scan contracts flip to `IMPLEMENTED` for the
delivered scope with explicit limits; `CsrGroup`, write paths, local storage, and unsupported
codecs stay placeholders. `support-matrix.json` and `build-manifest.json` regenerate from code;
the architecture map and `docs/` gain the scan contracts. Focused `storage`/`common`/`tools`
tests run first, then the bounded repository gates (`checkFormat`, `check`) with `git status
--porcelain` clean of stage files.

## Risks / Trade-offs

- [Bit-packing layout misread: bit order, partial chunks, sign extension, FoR on signed types]
  -> the Python reference decoder validates every fixture segment against oracle outputs before
  the Java codec lands; facts are recorded in this change's wire-facts notes.
- [Zero-copy view paths could outlive their leases] -> views retain the page lease by
  construction and every failure path is scope-leak-checked; decompression paths copy and are
  the default under review.
- [The multi-node-group fixture may bloat the repository] -> minimal schema, rows just past the
  node-group boundary, and a manifest-recorded size budget; if the budget fails, reduce to the
  boundary value and record the deviation in the manifest.
- [Visibility variants not exercised by oracle fixtures (per-slot deletion arrays, mixed
  vector statuses)] -> synthesized in-memory version frames unit-test every status branch, in
  addition to the end-to-end deleted-rows fixture.
- [Zone-map bounds on updated data would be stale] -> only clean checkpointed files are in
  scope; the update path is a placeholder, and this invariant is stated in the support entry.
- [DATE output semantics differ across layers] -> dates decode as INT32 day counts using the
  shared stage-04 value vocabulary; string rendering stays at the API boundary, and
  differential tests compare against the oracle's rendered output converted through the same
  vocabulary.

## Migration Plan

No durable Ladybug4j formats exist; the change adds scan contracts in `storage`, extends the
stage-06 version-info record, flips support entries, and adds fixtures with manifests. Rollback
is a source revert; every test path asserts fixture hashes and read-only file invariance.

## Open Questions

- Whether any required fixture actually triggers ALP or a codec outside the required set:
  resolved during fixture generation and recorded in the manifest.
- Exact boolean bit-packing bit order and partial-chunk padding at `v0.21.1`: verified by the
  reference decoder against fixture bytes in the codec task.
- Final size of the multi-node-group fixture: measured at generation time against the manifest
  budget.
