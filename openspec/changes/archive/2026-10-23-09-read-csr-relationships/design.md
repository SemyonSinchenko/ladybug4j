# Design

## Context

Stages 01-08 deliver the pinned toolchain and oracle fixtures, F0 header/page inspection, W0 WAL
inspection, F1 catalog/storage metadata (`storage.StorageMetadata` already carries relationship
groups, per-inner node pairs, per-direction `NodeGroupMetadata`, CSR offset/length `ColumnChunk`
records, table statistics, and version metadata), the execution memory model (`common`:
`ValueVector`, `DataChunk`, selections, Arrow-polarity validity, leases/scopes, reusable packed
parent/child slices), projected node-column scans, and byte-view string kernels. `storage.CsrGroup`
is still a marker placeholder, `NodeGroup.open` rejects CSR-format groups, `Column` has no
internal-ID value form, and the metadata reader assumes every inner relationship table persists both
directions. See `proposal.md` for motivation and `specs/storage/native-csr-scan/spec.md` for the
behavior contract.

Native facts confirmed against `git show v0.21.1:` while planning (implementation must re-verify
them the same way; the `ladybug/` working tree is on a newer commit):

- Geometry: page size 4096, `DEFAULT_VECTOR_CAPACITY` 2048, `NODE_GROUP_SIZE` 131072, and
  `CSR_LEAF_REGION_SIZE` 1024 (`min(2^10, NODE_GROUP_SIZE_LOG2 - 1)`). `PACKED_CSR_DENSITY` is
  `0.8`, so a leaf region may end with padding gaps after its last list.
- `ChunkedCSRHeader` holds two `UINT64` columns, offsets and lengths, with capacity
  `NODE_GROUP_SIZE`. `getStartCSROffset(node)` is `0` for node 0 and `offset[node - 1]` otherwise;
  `getEndCSROffset(node)` is `offset[node]` (clamped); `getCSRLength(node)` is `length[node]`; a
  gap is `end - start - length`. The last node of a leaf region has its offset replaced by the
  region's end, so offsets include region padding. Header value counts may be below 131072; nodes
  beyond the header are empty.
- `CSRNodeGroup::serialize` writes group index, compression flag, format, "has checkpointed data",
  and then `ChunkedCSRNodeGroup::serialize`: CSR offset chunk, CSR length chunk, data column chunks,
  start row index, and optional version info. The v0.21.1 stage-06 reader already decodes those
  frames; a group may legitimately carry no checkpointed data.
- `RelGroupCatalogEntry::getRelDataDirections` maps storage direction `FWD` to `{FWD}`, `BWD` to
  `{BWD}`, and `BOTH` to `{FWD, BWD}`. `RelTable::serialize` writes `nextRelOffset` and then only
  the `RelTableData` objects that exist, so a one-direction table serializes one direction record,
  not two.
- A relationship table's column 0 is the implicit neighbor-ID column and column 1 is the catalog
  `_ID` property; user properties follow by catalog column ID. Both ID columns are native
  `INTERNAL_ID` columns, whose pages store only the eight-byte offset; the reader injects the common
  table ID (neighbor table for column 0, relationship table for column 1). `InternalIDColumn`
  requests no null side-column.
- Relationship statistics cardinality can lag checkpointed deletions (native `TableStats` documents
  that it "is not always up-to-date"), so header/data geometry, not the statistic, governs reads.
  Checkpoint rewrites affected CSR regions, compacts deletes out of list lengths, fills region-end
  gaps, and resets persistent version/update info.
- The persistent multi-parent scan (`tryScanCachedTuplesPacked`) visits bound parents in ascending
  node-offset order, skips zero-child parents in the parent selection, packs children up to 2048
  per batch, records `packedChildOffsets` as a prefix sum over served parents plus a terminal child
  count, and resumes the current parent when its list exceeds the remaining capacity. A single
  served parent is reported flat with a `{0, childCount}` slice.
- `RelTable::initScanState` sorts bound positions by node offset, partitions them by node group,
  and scans one node group at a time for multi-group batches. `ScanRelTable` applies a neighbor
  semi mask after decoding and before publishing the batch.

## Goals / Non-Goals

**Goals:**

- Add a read-only native-shaped CSR layer in `storage` that opens relationship groups from the
  stage-06 snapshot, decodes CSR headers safely, expands bound internal IDs into packed parent/child
  batches, and exposes exact degree/count helpers.
- Reuse the stage-05 `DataChunk`/`ValueVector`/selection primitives, stage-07 segment decoders and
  visibility, and stage-08 byte-oriented string handling rather than creating a second runtime
  hierarchy.
- Make native semantics observable and testable: persisted directions, self edges, gaps, zero-child
  parents, exact/tail capacities, high-degree cursor resume, deletes, masks, accounting, and
  differential oracle results.
- Correct the two narrow pre-existing contracts that cannot represent this stage: metadata direction
  decoding and the packed-slice parent representation/publication check.

**Non-Goals:**

- No relationship writes, local storage, transaction-local rows, update overlays, checkpoint
  merging, recovery, or WAL replay.
- No recursive/path expansion, variable-length traversal, or path-materialization operator.
- No index-backed relationship access and no native index content.
- No multi-inner relationship collection scan in one state (the planning/execution stage composes
  per-inner scans); no multi-table pattern planning or query binding.
- No flattening operator, distinct/aggregate operator, or `ResultSet` multiplicity propagation.
- No `TIMESTAMP` value decoding or nested relationship property decoding; the benchmark projects
  no relationship property, and those bodies stay stage-consistent placeholders.

## Decisions

### D1: Native-shaped relationship objects with a narrow public surface

`storage` gains `RelGroup`, `RelTable`, `RelDirection`, `CsrGroup`, and `RelTableScanState` as
public contracts, with `RelGroup` owning one `RelTable` per inner table, `RelTable` implementing
`StorageTable`, and each `RelTable` owning the `RelTableData` objects for its persisted directions.
`RelTableData`, `CsrChunkedNodeGroup`, `CsrNodeGroupScanState`, and the header helpers stay
package-private. `RelGroup.open(catalogEntry, storage, pageFile, nodeTableRowCounts,
nodeEntries)` performs the catalog/metadata cross-checks including native (unpartitioned) node
endpoints and the pending-WAL/shadow refusal, and `RelTable.scan(direction, projection, mask,
governor, scope)`
returns a reusable worker-local `RelTableScanState`; the governor/scope are the query execution
owner the packed descriptor uses for its off-heap buffers.

Alternative considered: one flat `RelTable` holding both directions behind a map. Rejected: native
serializes per-direction `RelTableData` and stage 16 needs the direction boundary visible; a map is
still used internally, but the public responsibility stays `RelTable`/`RelDirection`.

Alternative considered: expose only `RelTableScanState` and hide `CsrGroup`. Rejected: `CsrGroup` is
already a published contract and must become the implemented durable CSR group rather than stay a
marker.

### D2: Stored directions come from the catalog, not a fixed FWD/BWD pair

`StorageMetadata.InnerRelStorage` becomes a list of `RelDirectionStorage` entries, each carrying
its `RelDirection`, and `StorageMetadataReader` decodes exactly the directions named by the
relationship group's catalog `storageDirectionCode`. One-direction fixtures must round-trip one
record; `BOTH` keeps two in native `FWD`, `BWD` order. A scan-function relationship group serializes
`nextRelOffset` and no direction records, so the reader records an empty direction set for it and
`RelGroup.open` rejects the group as unsupported. A non-`NONE` storage format is rejected by the
metadata reader before any relationship record is interpreted, because its serialized layout is not
the native CSR layout. Opening a relationship group validates that the decoded set equals the
catalog set and that each direction's node pair resolves.

A scan for an absent direction raises the stable unsupported-feature diagnostic before any page
read; it never reverses another direction or fabricates neighbors. Self-relationship tables keep
the two collections distinct and resolve the neighbor table from the direction (destination for
`FWD`, source for `BWD`).

Alternative considered: keep the fixed `forward`/`backward` fields with nulls for absent directions.
Rejected: a list preserves native serialization order and makes "which directions were persisted"
a single validated value.

### D3: CSR headers are decoded on demand and validated before any row decode

Opening a `RelGroup` validates catalog/metadata structure and page ranges only; it reads no data
page. Each `CsrGroup` wraps an optional checkpointed body plus immutable CSR offset/length chunk
metadata and retains no decoded header arrays. The data-column geometry reuses the existing
chunked-column validation path, parameterized with the CSR data-row bound: relationship data rows
are not bounded by 131,072 - only the header's node slots are - so the CSR path must not inherit the
node-table row cap. Cursor arithmetic uses checked `long` values, and the selected positions of one
batch are carried as a `long` base plus `int` offsets within a batch window of at most 2,048 rows,
so a group wider than an inline 32-bit window is decoded without truncation.

A worker-local `CsrNodeGroupScanState` opens the offset and length `Column`s of the current group
and selectively decodes only the values needed for the bound parents (at most 2,049 entries for a
2,048-parent batch) into reusable scratch through the existing `Column` decoder. For each used list
it validates the local offset window, `start = (node == 0 ? 0 : offset[node - 1])`,
`end = offset[node]`, `start + length[node] <= end`, and `end <= dataRows` with checked arithmetic.
It also validates the group-level facts before use:

- each header chunk carries at most `NODE_GROUP_SIZE` `UINT64` values, no null side-column, and
  only the uncompressed, constant, or integer-bit-packing codec (boolean/ALP header codecs fail);
- offset and length counts agree, and header page ranges and segment sums fit the file geometry;
- the data chunked group starts at group-relative row zero, its last declared region end equals its
  row count, and nodes beyond the header count are empty;
- the data column count equals the catalog's relationship column count, and every projected
  column's segments cover the group's data rows.

Read safety does not depend on unrelated header entries: the reference decoder and fixtures verify
global monotonicity, while the scan validates every list range it actually addresses. A group with
no checkpointed data is a valid empty group with zero lists. Gap rows inside a region are never
scanned because scans use `[start, start + length)`.

Alternative considered: eagerly decode all headers at table open. Rejected: each header can hold up
to 2 MiB of decoded offsets/lengths and a real relationship table has many node groups; a durable
cache would also be shared mutable state across workers.

Alternative considered: validate data columns with a new CSR-specific segment walker. Rejected:
the existing `ChunkedNodeGroup` validation already checks chunk counts, segment sums, page ranges,
and codecs for a data-column set; only its node-group row cap is parameterized for CSR.

### D4: Packed expansion preserves the parent domain and resumes inside a list

`RelTableScanState` captures one bound batch (a `ValueVector` of internal IDs plus its selection),
copies the selected positions into reusable arrays, sorts them by node offset, and partitions them
by node group. For each node group it walks parents in ascending offset order and accumulates
visible, unmasked relationship positions as relative `int` offsets under one `long` window base until
the output capacity is reached. Zero-child parents contribute no parent entry. When a list is only
partially served, the scan state keeps the parent cursor and the next call resumes at the next
relationship row before advancing to another parent. Duplicate node IDs at distinct selected
positions are served once per occurrence.

The output chunk is the child domain: `ALL(0, childCount)` with `childCount <= 2048` and no more
than the output chunk's capacity. The parent domain is published as a `PackedChildSlices` descriptor
carrying an ordered parent-position buffer
(one bound-domain position per served parent, in serving order) and a prefix-offset array
`[0, ..., childCount]`. Every batch packs the parents whose visible children fit the 2,048-child
capacity; a one-parent batch publishes one slice. There is no separate one-parent mode: the
descriptor always records the served parents in serving order, matching the native packed scan. The
descriptor is installed on the output chunk's `DataChunkState`, so a batch reset clears it exactly
once.

This exposes a pre-existing stage-05 contract defect. `PackedChildSlices` currently retains a parent
`SelectionVector`, but native serving order is ascending node offset, which can be arbitrary
relative to the bound selection's position order, while Java's `INDEXED` selection requires strictly
increasing positions. The descriptor therefore changes to own an ordered int32 parent-position
buffer plus its prefix offsets; it no longer borrows the output selection or a selection snapshot.
Publication validates the descriptor's internal invariants (parent count, in-domain unique
positions, first-zero/monotonic offsets, terminal child count) and checks the terminal child count
against the output child count; it never compares the descriptor to the output selection. The
scanner fills reusable `int[]`/`long[]` scratch arrays and the descriptor copies them into its owned
buffers. Stage-05 `common` and `processor` tests and callers are updated in the same change.

Alternative considered: keep the parent `SelectionVector` and add a permutation form. Rejected:
that changes the selection invariant for every consumer to serve one operator, while an ordered
position buffer is exactly what a packed slice needs.

Alternative considered: return a separate result record instead of installing packed state. Rejected:
the runtime hierarchy puts factorization state on `DataChunkState`, and native attaches
`PackedChildSlices` to the output state for synchronous consumers.

### D5: Relationship columns reuse the segment decoders; internal IDs need an explicit value form

`Column` gains an `INTERNAL_ID` pairing for logical 42 / physical 14: the on-disk body is an
eight-byte offset and the column carries one common table ID. `scanPositions` writes
`output.setId(row, new InternalId(commonTableId, offset))`; no null side-column is allowed. The
neighbor column's common ID is the neighbor table ID; the `_ID` column's common ID is the
relationship table ID, and its offsets are bounded by the inner table's `nextRelOffset`. Other
relationship properties use the existing fixed-width, boolean, and string decoders unchanged.

`Column` gains a package-private long-base scan entry for fixed-width, boolean, internal-ID, and
string position decode, so a CSR data group can exceed the inline int position window without
truncating a batch. Every expansion projection includes the neighbor-ID column; a projection without
it is rejected because children without neighbor identity are unusable for an extend, and count-only
access has the degree helpers. A relationship scan opens the neighbor-ID column first, decodes
candidate positions, validates neighbor offsets against the neighbor table row count, short-circuits
an enabled mask with no masked offset before any column decode, applies the mask to those candidates,
and only then opens/decodes projected relationship properties for the surviving positions. Unprojected columns are
never opened. `TIMESTAMP` (logical 35 / physical INT64) remains a stage-07-consistent placeholder
even though its physical body is an integer; nested/extension types fail before page reads with the
relationship scan's support entry.

Alternative considered: decode properties first and filter afterward. Rejected: the proposal and
native neighbor-mask path make neighbor decode the pruning point, and the counters must prove that
property pages are not read for unmasked neighbors.

### D6: Visibility and degree computation

Every CSR data chunked group's committed visibility is applied to the relationship positions before
they enter a packed batch, using the same `CommittedVisibility` implementation as node scans. Header
lengths already reflect checkpointed deletions, so a clean file's visible rows normally equal the
declared length; applying visibility remains mandatory for records that do survive a checkpoint and
for synthesized tests.

`RelTable.degree(direction, nodeOffset)` returns the exact visible degree. It may use
`length[node]` only when the group's visibility tracks no hidden row and no neighbor mask applies;
otherwise it counts visible positions in the declared list. The helper uses the same selective
header decode for the addressed node range, so it does not cache a group header. Batch and degree
visibility walks use `isVisible(long)` with a long base and record relative int offsets, so a group
wider than 2^31 rows is never truncated. `RelTable.count(direction, start, endExclusive)` sums the same exact degrees over
a half-open bound-node range. Both helpers have an optional enabled neighbor-mask overload; when a
mask is present they decode neighbor IDs and intersect it before counting. Predicate-filtered counts
are not claimed because this stage does not evaluate value predicates.

Alternative considered: trust header lengths unconditionally. Rejected: version records can still
hide rows and the distinction is exactly what the degree tests must pin.

### D7: Accounting covers parent and child semantics

`ScanMetrics` gains counters for served parents, emitted children, and rows dropped by a neighbor
mask; page/byte/value/copy counters and the emitted-morsel counter reuse the existing vocabulary.
CSR scans reuse `SEMI_MASK_EMPTY` (an enabled neighbor mask with no masked offset) and record
row-level visibility drops; `VISIBILITY_EMPTY` remains a node-scan page skip. Degree and count
helpers accept a caller-owned `ScanMetrics` so their reads expose the same stable accounting; no
value-predicate zone map is claimed this stage. Counters are worker-local and repeated identical
reads must produce identical snapshots. `FormatInspector.Report` gains a deterministic CSR section built from
catalog/metadata facts only: group, inner table, stored directions, node-group count, header value
count, data rows, per-column codecs, support status, and delivered scope.

Alternative considered: a separate CSR metrics type. Rejected: one per-scan accounting record keeps
node and relationship scans comparable and avoids a parallel counter vocabulary.

### D8: Failure, cancellation, and lease discipline

Opening is validation-only; a failed open publishes no table. Scan failures leave the output
unpublished: positions are accumulated in scratch, output vectors are written only after header,
identifier, mask, and count validation, and the output chunk is reset only on the success path.
Header decode uses the existing one-segment-at-a-time page leases, so no lease crosses a batch. The
scan state's reusable position/offset scratch is plain heap state; the installed descriptor owns and
releases its own buffers through the output chunk reset. A scope close or injected page failure
during a read surfaces as a deterministic exception, publishes no partial batch, and leaves no
outstanding lease; the worker thread's interrupt status is checked between batches and before
publication, and interruption fails deterministically. There is no unbounded wait or background
thread.

Alternative considered: reuse the stage-05 cancellation harness directly. Rejected: the harness is
test-side and query-shaped; CSR tests need a storage-level injected failure plus the existing scope
leak checks.

### D9: Fixtures, reference decoder, and differential oracle

Fixture generation uses the released `lbug_cli` asset at tag `v0.21.1` (URL and SHA-256 recorded in
the manifest), consistent with the native-oracle policy. New fixtures under
`fixtures/native-v47/csr-scan/`:

- `csr-scan-db`: a small graph with `Person`-like and `Place`-like node tables and several
  relationship groups, including a self-relationship (`knows`), both stored directions, empty,
  single, mixed, degree 2047/2048/2049 lists, multiple CSR node groups, an `INT64` and a `STRING`
  relationship property, and a `TIMESTAMP` property that must remain an explicit placeholder.
- `csr-direction-db`: relationship tables declared `FWD`-only and `BWD`-only.
- `csr-deletes-db`: checkpointed relationship deletions inside and at the end of lists.
- Negative fixtures: deterministic byte mutations of header offsets, lengths, data row counts,
  column counts, and page ranges at recorded offsets.

The fixture generator also captures native query results for full and per-node expansions in both
directions, self edges, deletes, and property projection. A checked-in
`tools/csr-scan-reference-decoder.py` decodes the catalog/metadata CSR headers and emits the
expected adjacency lists for the small fixtures; Java tests compare against both the reference
decoder and the oracle captures. A multi-node-group source table is generated only if it stays
under the manifest size budget; otherwise the multi-group geometry is covered by the synthetic
builder and the deviation is recorded. Negative fixtures are produced by a checked-in deterministic
script.

Alternative considered: reuse the stage-07 node-scan fixtures. Rejected: they contain no
relationship data.

### D10: Support metadata, ownership, and gates

`CsrGroup` flips to implemented for the delivered directional read scope. New public contracts get
one support entry each (`RelGroup`, `RelTable`, `RelDirection`, `RelTableScanState`), with explicit
limits for absent directions, foreign storage, partitioned endpoints, writes, recursive traversal,
and unsupported property bodies. `StorageTable` and `NodeGroup` descriptions stop calling relationship storage a
placeholder. `OwnershipMetadataTest` gains the new classifications, the architecture map and
`docs/` gain the CSR rows, and `support-matrix.json` plus `build-manifest.json` regenerate from
code. Focused `storage`/`common`/`tools` tests run first, then `checkFormat` and `check`, with
`git status --porcelain` clean of stage files.

## Risks / Trade-offs

- [CSR offset/length or gap semantics are misread] -> the Python reference decoder validates header
  decoding and adjacency lists against the oracle before Java expansion lands; facts are recorded
  in the change's `native-wire-facts.md`.
- [Changing metadata direction decoding regresses the stage-06 fixture path] -> `BOTH` keeps the
  existing layout and the new one-direction fixtures prove the gated path; the stage-06 metadata
  tests run alongside the new ones.
- [Correcting packed-slice publication destabilizes stage-05 reuse] -> update the existing stage-05
  tests to the correct parent/child independence and re-run the common vector suite, including the
  reuse stress test.
- [Zero-rel groups serialize differently from populated groups] -> opening accepts both "no
  checkpointed data" and a checkpointed empty body, and a fixture plus synthetic case covers each.
- [Large multi-group CSR fixtures bloat the repository] -> minimal columns, rows just past the node
  group boundary, a manifest size budget, and a synthetic fallback recorded when the budget is not
  met.
- [Applying visibility twice could double-drop checkpointed deletes] -> checkpoint-compacted rows
  never appear in the list range; version records are applied only to rows the header still exposes,
  and the deletes fixture plus synthesized hidden-row case pin both paths.
- [Internal-ID table IDs are lost on disk] -> the column's common table ID is explicit in the
  projection descriptor; tests assert neighbor and relationship IDs separately, including a
  self-relationship table where both endpoint IDs are equal.
- [Neighbor masks and packed parent slices can disagree after filtering] -> prefix offsets are
  rebuilt from post-mask child counts, and the flattened-equivalence test covers masked and
  unmasked batches.

## Migration Plan

No durable Ladybug4j format exists. The change replaces the `CsrGroup` marker with the directional
read surface, changes `StorageMetadata.InnerRelStorage` to a direction list, extends `Column`,
`ScanMetrics`, `DataChunkState`, and `PackedChildSlices`, and adds relationship fixtures and
manifests. Internal callers and stage-05/06 tests are updated in the same change; no compatibility
shims or deprecated aliases are added. Rollback is a source revert; native artifacts are opened
read-only and every test path asserts unchanged hashes.

## Open Questions

- Whether the native multi-node-group CSR fixture fits the manifest size budget: resolved during
  generation; if not, the fixture is reduced to the boundary case and the synthetic multi-group
  coverage is recorded in the manifest.
- Whether any required fixture projects a relationship property type outside internal ID and the
  supported fixed-width/string bodies: resolved by the generated schema and captures; unsupported
  bodies remain placeholders rather than guessed decoders.
