# Design

## Context

Stages 01-09 deliver the pinned toolchain and oracle fixtures, F0 header/page inspection, W0 WAL
inspection, F1 catalog/storage metadata, the execution memory model, projected node-column scans,
byte-view string kernels, and directional CSR expansion. Stage 10 starts from these concrete facts:

- `storage.StorageMetadata.NodeTableStorage` already carries one `IndexStorageInfo` per persisted
  index: name, type, table ID, column IDs, physical key-type codes, primary/builtin flags, the
  bounded opaque storage-info bytes, and a source location. `catalog.CatalogEntry.IndexPayload`
  separately carries the catalog declaration: type name, table ID, user index name, property IDs,
  and an opaque auxiliary buffer.
- `storage.StorageIndex` is still a marker interface; `NodeTable` has no index surface, and no
  index page or tree byte is interpreted anywhere.
- `storage.PageFile` owns read-only positioned page access; `storage.PageRangeReader` streams one
  contiguous bounded range. `common.compat.ser.FormatReader` reads bounded little-endian bytes.
- `common.vector.ValueVector` exposes typed values and UTF-8 byte views without a `String` per row;
  `storage.NodeTable.scan` decodes committed, visible node columns; `CommittedVisibility` provides
  row visibility.
- `common.memory.MemoryOwner`/`MemoryScope`/`MemoryGovernor` provide the single owning allocation
  and accounting path.

See `proposal.md` for motivation and `specs/storage/indexes/spec.md` for the behavior contract.

Native facts confirmed against `git show v0.21.1:` while planning (implementation must re-verify
them the same way; the `ladybug/` working tree is on a newer commit):

- `IndexInfo` serializes `string name`, `string indexType`, `u64 tableID`, a `u64`-counted
  `vector<u32> columnIDs`, a `u64`-counted `vector<u8> keyDataTypes` of `PhysicalTypeID` codes, then
  one-byte `bool isPrimary` and one-byte `bool isBuiltin`.
- `PrimaryKeyIndexStorageInfo` serializes exactly two `u32` page indices,
  `firstHeaderPage` and `overflowHeaderPage` (8 bytes). `ArtPrimaryKeyIndexStorageInfo` serializes
  the current tree form as `u32 startPageIdx`, `u32 numPages`, `u64 treeSize` (16 bytes); a
  variable-length 0.17 entry list is also accepted by native deserialization because the storage
  version does not distinguish it.
- A native hash index starts at `firstHeaderPage` with two 4096-byte pages holding
  `NUM_HASH_INDEXES = 256` `HashIndexHeaderOnDisk` records (32 bytes each:
  `u64 nextSplitSlotId`, `u64 numEntries`, `u64 firstFreeOverflowSlotId`, `u8 currentLevel`,
  7 padding bytes; `INDEX_HEADERS_PER_PAGE = 128`). The disk-array collection begins at
  `firstHeaderPage + 2` and must expose exactly `2 * NUM_HASH_INDEXES = 512` arrays: 256 primary
  slot arrays followed by 256 overflow slot arrays.
- A `DiskArrayCollection::HeaderPage` is a page of 255 16-byte `DiskArrayHeader` records
  (`u64 numElements`, `u32 firstPIPPageIdx`, 4 padding bytes), followed by `u32 nextHeaderPage`
  and `u32 numHeaders`; a PIP page is `u32 nextPipPageIdx` plus 1023 `u32` array-page indices; an
  array page stores aligned slot records (`bit_ceil(sizeof(Slot<T>))`, 16 elements per page for the
  accepted key widths).
- A hash slot is a 32-byte header (`uint8 fingerprints[20]`, `u32 validityMask`,
  `u64 nextOvfSlotId`) followed by `min((256 - 32) / sizeof(SlotEntry<T>), 20)` entries of
  `{key, u64 value}`. `SlotEntry<T>` pads the key to eight-byte alignment, so an `INT64`/`INT32`
  entry is 16 bytes (14 slots) and a native `string_t` entry is 24 bytes (9 slots); every accepted
  slot record is 256 bytes after alignment.
- Native hashing is `murmurhash64` over the key; signed integrals hash the two's-complement value,
  `double`/`float` normalize `-0` to `0`, strings hash eight-byte blocks with
  `combineHashScalar`, and the remainder is zero-extended. The sub-index is
  `(hash >>> 56) & 0xFF`; the fingerprint is `(hash >>> 48) & 0xFF`; the primary slot is
  `hash & levelHashMask`, promoted to `hash & higherLevelHashMask` when below `nextSplitSlotId`.
- Native ART serializes the key with sign-flipped big-endian integrals, IEEE-transformed
  big-endian floats, `int128` high/low halves, and escaped UTF-8 strings (bytes 0 and 1 gain a
  leading 1, then a 0 terminator). A node is `varuint prefixSize`, prefix bytes,
  `varuint offsetCount`, `varuint` offsets, `varuint childCount`, then per child one edge byte, an
  eight-byte little-endian `childSize`, and the child node; the total consumed bytes must equal
  `treeSize`. Range traversal uses this order-preserving encoding.
- The benchmark builds six non-unique ART secondary indexes: `Place.name`, `Tag.name`,
  `Person.firstName`, `Person.lastName`, `Person.birthday`, and `Comment.length`. Every node table
  also carries the builtin primary `_PK` HASH index. Primary-key IDs are `INT64`; `birthday` is
  `DATE`, whose physical type is `INT32`; `Comment.length` is `INT64`; the other secondary keys are
  `STRING`.
- Catalog index-entry names are internal `<tableID>_<userName>` names, while `IndexInfo.name` in
  the per-table metadata is the user name. The two sources therefore match by table, indexed
  column/property, and type, not by raw name.
- Native visibility is `NodeTable::isVisibleNoLock(transaction, offset)`: a row is visible only
  when its offset is inside a decoded node group and its checkpointed version records allow it.
  Index lookup passes this predicate into the index so deleted rows never surface.

## Goals / Non-Goals

**Goals:**

- Replace the marker `StorageIndex` with a read-only native-shaped index contract, typed metadata,
  storage-info/entry records, lazy loading, and one owning index store.
- Deliver I0: functional primary equality, secondary equality, and ordered range lookup for the
  benchmark key types through an honestly reported `NATIVE`, `REBUILT`, or `SCAN` path.
- Implement strict, independently gated native hash and ART loaders whose bytes are never guessed.
- Reuse stage-05 vectors/memory, stage-06 metadata, stage-07 scans/visibility, and stage-08 string
  byte views rather than adding a second runtime hierarchy or converting keys to Java objects.
- Make access mode, rebuild cost, validation failures, and differential coverage observable and
  testable without importing planner or processor behavior into storage.

**Non-Goals:**

- No index DDL, insert/delete/update, checkpoint writing, rollback, WAL index replay, or durable
  index creation.
- No planner operator, optimizer access-path selection, physical index-lookup operator, or
  `EXPLAIN` implementation; stage 10 exposes the metadata those stages consume.
- No extension indexes, composite keys outside the accepted matrix, recursive/geospatial/FTS/HNSW
  indexes, or a second on-disk format.
- No native hash string-overflow-file loader unless the fixture matrix fully establishes that
  layout; string primary indexes remain rebuildable/scan-only in that case.
- No eager full-slot validation on every open; structural headers and every probed chain are
  validated, and tests exercise all reachable chains.
- No claim of F2-HASH or F2-ART merely because I0 works.

## Decisions

### D1: One native-shaped read-only contract with an owning store

`storage.StorageIndex` becomes the public index boundary, preserving the native class name. It
exposes `IndexInfo info()`, `boolean isPrimary()`, `IndexConstraintType constraintType()`,
`IndexDefinitionType definitionType()`, `boolean supportsEquality()`, `boolean supportsRange()`,
`List<IndexStorageEntry> storageEntries()`, and the lookup/range methods. Nested `InsertState`,
`DeleteState`, `UpdateState`, and `Visibility` are small contracts; insert/delete/update/finalize/
checkpoint methods are default methods that throw the stable unsupported-feature diagnostic before
any allocation. `IndexInfo` is a record with the native serialized fields. `IndexStorageInfo` is a
sealed interface with `Hash`, `Art`, and `Opaque` variants; `IndexStorageEntry` is a record of
component, `PageRange`, and size bytes.

`IndexStore` is the `EXECUTION_GLOBAL` owner opened from the catalog, storage metadata, open
`NodeTable`s, `PageFile`, governor, and scope. It validates declarations without reading index
pages, creates one package-private `IndexSlot` per declaration, and loads/rebuilds a slot on first
use. `IndexDescriptor` is the immutable planning/inspection view: declaration, key type, constraint,
definition, storage-info form, storage entries, planned/effective `IndexAccessMode`, key
capabilities, rebuild estimate, and unsupported reason. `IndexSlot` owns the loaded `StorageIndex`
and its rebuild buffers; `IndexStore.close()` closes every slot exactly once and is idempotent.
Native page leases are scoped to one call and never outlive it; a multi-page ART traversal keeps
one bounded tree lease for that call. Rebuilt buffers are owned by the index slot and released on
store close or load failure.

Alternative considered: one fully materialized index map opened at database open. Rejected: it
forces every index's memory and validation cost on every open, hides corrupt chains that are never
touched, and would make the cold benchmark's startup accounting inseparable from query cost.

Alternative considered: keep `StorageIndex` as a marker and expose only `IndexStore` methods.
Rejected: the native `Index` contract is already the storage boundary later planners and physical
operators need, and the project preserves recognizable Ladybug responsibilities.

### D2: Metadata decoding is separate from the stage-06 snapshot

`IndexMetadataReader` consumes the already-decoded `StorageMetadata.IndexStorageInfo` fields and
interprets only the storage-info buffer: exactly 8 bytes for `HASH`, exactly 16 bytes for `ART`,
and opaque for every other type or size. It cross-validates the per-table declaration against the
catalog `IndexPayload` by table, indexed column/property, and type; the user name comes from the
payload while the primary `_PK` index has no catalog entry. A known type with an unrecognized
storage-info size remains an inspectable `Opaque` entry that is not selectable; the established
size must still be internally valid (page ranges, tree bounds, and key/column consistency) before
it can be selected. Missing or duplicate declarations, a declaration whose table ID differs from
its containing table, a non-builtin primary, or a table/column that does not resolve are
declaration errors. Composite keys remain inspectable but unavailable, and every non-primary
declaration must have exactly one catalog entry.

The stage-06 reader stays unchanged: it continues to decode the `IndexInfo` prefix and bounded
buffer without interpreting index content. This keeps the stage boundary visible and lets stage 10
report metadata-only inspection without reading index pages.

Alternative considered: parse storage info inside `StorageMetadataReader`. Rejected: it would
reinterpret index bytes in the catalog/metadata stage that explicitly promised opaque buffers, and
would make stage 06 depend on stage 10 layouts.

### D3: Native hash loading is structural at open and checked per probe

`HashIndexLayout` computes the native geometry rather than hard-coding offsets: two header pages,
128 headers per page, 512 disk arrays, 255 headers per collection page, 1023 page indices per PIP,
and the aligned slot stride from the key width. `HashIndexLoader` reads the two header pages and
the collection header chain, validates the 256 on-disk headers (`currentLevel <= 63`,
`nextSplitSlotId < 1 << currentLevel`, entry count against primary/overflow slot capacities, native
empty-index invariant), validates every used PIP/page index against file geometry and cycle
bounds, and then publishes a `HashIndex`. Slot contents are read lazily through bounded
4096-byte scratch copies; no page buffer is retained after a probe. Each probe validates the
slot's validity mask, fingerprint bytes, overflow link, and key width before publishing a result.

A probe computes the native hash and sub-index, checks `numEntries == 0` before touching slots,
walks the primary slot and overflow chain with a visited-slot set and a bound derived from the
overflow array size, skips invalid entries and mismatched fingerprints, decodes the key in its
native width, compares with native equality, checks the value offset against the table cardinality,
and applies the supplied visibility predicate. A failed probe publishes no value. Every page index,
PIP link, slot index, validity bit, and chain link is checked before use.

`STRING` key types require the native overflow-file handle for values longer than 12 bytes. The
fixture matrix may establish that sub-layout; until it does, a native hash index with `STRING` keys
is reported unsupported and the disclosed rebuild/scan path is used. The benchmark primary keys are
`INT64`, so F2-HASH can be claimed for the fixed-width matrix without claiming string overflow.

Alternative considered: decode all slots eagerly into heap arrays. Rejected: unbounded memory,
duplicated native pages, and unnecessary corruption work for an index the query may never use.

### D4: Native ART loading is bounded, iterative, and ordered

`ArtIndexLoader` reads the 16-byte tree info, validates that the page range and `treeSize` fit the
file, and walks the tree through a bounded stream over `[startPageIdx, startPageIdx + numPages)`
whose logical end is exactly `treeSize`. The walk uses an explicit heap stack, not Java recursion,
so a hostile deep tree cannot overflow the call stack. Each node checks prefix length, offset count,
child count (at most 256), each child size, edge uniqueness, and that sibling ranges exactly tile
the declared parent body; the total consumed bytes must equal `treeSize`. Child entries are read
into a small per-frame array and visited in ascending edge-byte order, matching the order-preserving
key encoding. Legacy entry-list storage info and any unestablished node form are rejected as
unsupported rather than guessed.

Equality compares encoded key bytes along the prefix/edge path. Range traversal maintains the
current encoded key, prunes subtrees outside the upper bound, applies both inclusive/exclusive
bounds only at leaf offsets, and returns visible offsets in key order with equal-key offsets sorted
ascending. A finite result cap stops the traversal deterministically and reports truncation.

Alternative considered: materialize the whole disk tree in Java objects at load. Rejected: it
abandons the native disk-backed representation, multiplies memory, and makes a corrupt tree fully
resident before the first check.

### D5: Rebuild fallback uses primitive, memory-governed structures

`IndexStore` rebuilds lazily on first use when no native path is available. It scans the indexed
column through the existing `NodeTable.scan` in ascending node offset, skips nulls and invisible
rows, and feeds an index-specific builder:

- Primary equality uses a primitive open-addressing table keyed by the native hash, with a byte
  arena for string keys. A second visible row with the same key is corruption and fails the
  rebuild.
- Ordered secondary uses the native order-preserving key encoding in a byte arena plus parallel
  key-offset/key-length/row-offset arrays. A primitive merge sort over that arena orders the
  permutation without boxing or a per-row object; equality and range lookup are binary searches
  over the sorted permutation.

Both builders reserve their complete heap-array footprint through `MemoryGovernor` before
allocation, grow geometrically, and publish only after the whole build succeeds. The arrays are
owned by the index slot's `RebuildMemory` shell for the store lifetime; scope cancellation is
checked during rebuild and traversal. A denied allocation, interruption, or parse failure closes
the partial owners and leaves the slot unloaded. The result is cached for the process lifetime
only; no file is written or checkpointed. If the key type is outside the rebuild matrix or memory
admission is denied, the descriptor falls back to `SCAN` with the precise reason.

Alternative considered: use `HashMap<String, Long>` and `TreeMap<byte[], Long>`. Rejected: it
converts every key to a Java object, allocates per row, and mismatches the project's byte-oriented
execution and ownership rules.

### D6: Lookup APIs are allocation-free batch operations

Lookup methods take a `ValueVector` plus a position, a caller-owned `long[]` output, a maximum
result count, a `Visibility`, and a worker-local `IndexReadContext`; they return a count or `-1`
for a primary miss. They never create a Java `String`, `Long`, per-key array, or result record per
key: the context owns the page buffer, encoded probe/bound keys (`IndexKeyCodec.encodeInto`), leaf
offsets, and reusable ART range frames, all reserved through the memory governor. The context also
carries the per-read counters and reports per call whether the cap cut off further visible rows,
so a published index is immutable and safe for concurrent readers. `lookupAll` sorts equal-key
offsets ascending; `scanRange` returns key-then-offset order. A null key is a miss; an absent
(`null` vector) range bound is unbounded, while a present bound holding a null value yields zero
rows, as native `ArtPrimaryKeyIndex::rangeScan` does; inverted bounds produce zero rows. A store lookup on an index that is not
served by an index structure (placeholder or `SCAN` fallback) fails with the stable
unsupported-feature diagnostic rather than returning a value that looks like a miss.

The no-allocation rule covers key values and results. A native call still takes the page leases D1
requires: a hash probe leases and copies each probed slot page into the context's scratch page,
and an ART call opens one bounded tree stream with one lease, re-reading its pages because no page
cache exists. Each lease is a small handle object per call, never per row or per entry; pooling
leases or adding a page cache waits until a measured lookup operator needs it.

Alternative considered: return `List<Long>` or a Java record per match. Rejected: it violates the
no-boxing hot-path rule and makes the later index-lookup operator copy results anyway.

### D7: Visibility and row bounds are applied before publication

Every lookup receives a `StorageIndex.Visibility` from the table (`NodeTable.isVisible(offset)`).
An offset is checked against the decoded table cardinality before visibility; an out-of-range
offset is corruption, while an invisible offset is simply skipped and counted. For primary
duplicates, the probe continues past invisible entries so a visible duplicate can still be found.
Rebuilds apply the same predicate while scanning, so a rebuilt index never publishes a deleted row.

Alternative considered: let the later operator filter visibility. Rejected: index results would
temporarily expose deleted rows, the access-path differential would compare different domains, and
the native index contract already filters visibility.

### D8: Native capabilities are explicit, independent gates

`IndexCapabilities` carries two compile-time gates, `nativeHash` and `nativeArt`, false until the
corresponding complete fixture matrix passes. While a gate is closed, `IndexStore` never opens the
native pages for that index type; it reports `REBUILT` or `SCAN` and keeps the opaque bytes
inspectable. While a gate is open, a supported layout is read and any corruption fails
deterministically; there is no silent fallback from corrupt native bytes. The support matrix and
build manifest mention F2-HASH/F2-ART only when the gate is open and the matrix test passes.

`IndexDescriptor` records the planned mode and the effective mode after load, so stage 14 can cost
`NATIVE`, `REBUILT`, or `SCAN` without re-deriving capabilities. `IndexAccessPath` (nested in
`IndexDescriptor`) carries the mode, index name, capability reason, and rebuild estimate.

Alternative considered: try native, catch any failure, and rebuild. Rejected: it hides corruption,
makes results depend on which chain happened to be touched, and makes the benchmark's index mode
nondeterministic.

### D9: Accounting, cancellation, and cleanup are part of the index contract

`IndexMetrics` is a single-writer counter set plus immutable snapshots (one per slot for the load
or rebuild, one per `IndexReadContext` for reads): pages read, slots probed,
chain slots visited, keys compared, entries returned, entries hidden by visibility, range nodes
visited, result truncations, rebuild entries/bytes/nanos, and the selected mode. Rebuilds also
report `MemoryGovernor` reservations and high-water behavior through the existing memory metrics.
Loads, rebuilds, and traversals check interruption or scope closure at page/node/entry boundaries
and throw a deterministic failure before publishing a partial result. Every `PageFile.Lease` is
closed in a `finally` block. A cancelled load or rebuild publishes nothing and leaves the slot
retryable; a slot that failed on corruption remains unusable until the store is closed (stage 10
has no repair or retry API for corrupt bytes). The first load runs under a per-slot lock that other
callers wait on for at most a bounded timeout, failing deterministically afterwards; descriptor
reads never wait. `IndexStore.close()` closes every owned buffer exactly once.

Alternative considered: reuse `ScanMetrics`. Rejected: slot probes, chain visits, and rebuild cost
are index-specific, and sharing the scan counter would make scan and index reporting ambiguous.

### D10: Fixtures and differential checks are the acceptance instrument

A new `tools/generate-index-fixtures.py` uses the released `lbug_cli` v0.21.1 asset (URL and
SHA-256 recorded), builds a small database with `INT64` primary keys and the six benchmark
secondary indexes over `STRING` and `DATE` keys, and captures native equality/range outputs. It
also generates edge fixtures for empty/single/multi-node ART trees, duplicate secondary keys,
minimum/maximum bounds, missing keys, and checked mutations of hash headers/slots/chains and ART
tree bytes. `tools/index-reference-decoder.py` independently decodes the metadata declarations and
the hash/ART page structures so Java loaders are verified before differential tests run. The
manifest records oracle provenance, hashes, expected outputs, and a required-case checklist;
verification fails before any index test when coverage or hashes disagree.

## Risks / Trade-offs

- **Native hash string overflow is not established** → keep `STRING` hash indexes out of the
  F2-HASH claim, report them unsupported, and use the rebuilt ordered path; do not guess the
  overflow-file layout.
- **Native ART disk child order can differ from in-memory order** → read child entries and visit
  them in ascending edge-byte order, and differential-test result sets rather than relying on
  native's raw traversal order.
- **Lazy slot validation defers corruption discovery** → validate all headers/disk arrays at load,
  validate every probed chain, and add a test-only full-chain validator that exercises every
  reachable slot for negative fixtures.
- **Rebuild cold cost and RSS can be large** → rebuild lazily, account through the governor,
  expose the estimate to planning, and report rebuild bytes/nanos separately from native reads.
- **Catalog and metadata names differ** → match by table/property/type and use the payload's user
  name; test the internal-name case explicitly.
- **Per-page lease overhead in a probe** → reuse one 4096-byte scratch page and one lease per read;
  measure before adding a page cache, and do not retain mapped pages in the index.
- **Capability gates can drift from the fixture matrix** → make the matrix test the only switch
  that updates the constants and regenerate the support matrix/build manifest in the same change.
- **Stage 10 can accidentally grow into planner work** → expose `IndexDescriptor` metadata only;
  do not add logical operators, access-path costing, or `EXPLAIN` output here.

## Migration Plan

No durable migration exists: stage 10 adds no Ladybug4j on-disk format and never writes a native
index. Internally, the marker `StorageIndex` is replaced by the real contract, `NodeTable` gains
index lookup/open surface, and storage support entries, ownership metadata, the architecture map,
`support-matrix.json`, and `build-manifest.json` are updated in the same change. If the change is
rolled back, reverting the Java sources and regenerating the matrices restores the stage-09 state;
no fixture or database file must be rewritten.