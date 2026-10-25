# Native wire facts for stage 10 (verified against git tag v0.21.1 of ladybug/)

All facts below were checked with read-only `git -C ladybug show v0.21.1:<path>` against
commit `17a70e51c31b50d30231da32154d9ff4bef0d95f`.  The `ladybug/` working tree is on a newer
commit and was not used as implementation truth.  The fixture database in
`fixtures/native-v47/indexes/` was produced by the released `lbug_cli` v0.21.1 binary and decoded
independently by `tools/index-reference-decoder.py`.

## 1. Index declarations

`src/include/storage/index/index.h` (serialization in `src/storage/index/index.cpp`) defines
`IndexInfo`:

```
std::string name;
std::string indexType;
table_id_t tableID;              // u64
std::vector<column_id_t> columnIDs;   // u64 count, u32 elements
std::vector<PhysicalTypeID> keyDataTypes; // u64 count, u8 elements
bool isPrimary;                  // one byte
bool isBuiltin;                  // one byte
```

`IndexConstraintType` is `PRIMARY = 0`, `SECONDARY_NON_UNIQUE = 1`.
`IndexDefinitionType` is `BUILTIN = 0`, `EXTENSION = 1`.

`StorageManager` registers `HASH` (`PrimaryKeyIndex::getIndexType`) and `ART`
(`ArtPrimaryKeyIndex::getIndexType`).  Both registered `IndexType`s carry
`IndexConstraintType::PRIMARY`; the per-index `IndexInfo.isPrimary` flag still distinguishes the
builtin primary index from a non-primary ART index.  `CREATE ART INDEX` is allowed on a non-primary
property by `src/binder/bind/bind_ddl.cpp`, while plain `CREATE INDEX` (type `HASH`) is restricted
to primary keys.  This is why the benchmark's six ART secondary indexes are valid even though both
registered index types name PRIMARY: the validator checks the per-index flag, not the registry
constraint alone.

Catalog side: `IndexCatalogEntry` stores `indexType`, `tableID`, user `indexName`, property IDs,
and an opaque aux buffer.  The catalog entry's own name is the internal
`std::format("{}_{}", tableID, indexName)`; the user name is `IndexCatalogEntry::indexName` and is
also the per-table `IndexInfo.name`.  The builtin `_PK` index has no catalog entry.  Cross-checking
must therefore compare table ID, property/column ID, and type, and must take the user name from the
catalog payload rather than comparing raw catalog names.

Storage-info buffers:

- `PrimaryKeyIndexStorageInfo::serialize` writes exactly two `page_idx_t` values
  (`firstHeaderPage`, `overflowHeaderPage`), 8 bytes total.  `INVALID_PAGE_IDX` is
  `0xFFFFFFFF`.  An empty on-disk primary hash index carries two invalid page indices and no slot
  pages.
- `ArtPrimaryKeyIndexStorageInfo::serialize` writes `u32 startPageIdx`, `u32 numPages`,
  `u64 treeSize`, 16 bytes total.  A zero-entry ART tree serializes a root empty node whose
  `treeSize` is 3 bytes (three zero varuints), and an empty hash index may carry no header pages at
  all.

## 2. Hash geometry

Constants from `src/include/common/constants.h` and `src/include/storage/index/hash_index_utils.h`:

- page size 4096; `NUM_HASH_INDEXES = 256`; `NUM_HASH_INDEXES_LOG2 = 8`;
- `INDEX_HEADER_PAGES = 2`; `INDEX_HEADERS_PER_PAGE = 4096 / 32 = 128`;
- disk-array collection starts at `firstHeaderPage + 2`;
- the collection must expose exactly `2 * 256 = 512` arrays: primary arrays `0..255`, overflow
  arrays `256..511`;
- `SlotHeader::FINGERPRINT_CAPACITY = 20`; `SLOT_CAPACITY_BYTES = 256`.

`HashIndexHeaderOnDisk` (`hash_index_header.h`) is 32 bytes:

```
u64 nextSplitSlotId;         // offset 0
u64 numEntries;              // offset 8
u64 firstFreeOverflowSlotId; // offset 16, INVALID = UINT64_MAX
u8  currentLevel;            // offset 24
u8  padding[7];              // offset 25
```

`HashIndexHeader::validateOnDisk` accepts `currentLevel <= 63` and requires
`nextSplitSlotId < (1ull << currentLevel)`.  `HashIndex` construction additionally rejects
`numEntries > primarySlots * slotCapacity + overflowSlots * slotCapacity`, rejects a nonempty index
with fewer primary slots than `1 << currentLevel`, and rejects
`nextSplitSlotId > numPrimarySlots - (1 << currentLevel)`.  An empty index may have
`numEntries == 0 && numPrimarySlots == 0` with level 1 and nextSplit 0.

`DiskArrayHeader` (`src/include/storage/disk_array.h`) is 16 bytes: `u64 numElements`,
`u32 firstPIPPageIdx`, `u32 padding`.  `DiskArrayCollection::HeaderPage` holds
`(4096 - 4 - 4) / 16 = 255` headers, then `u32 nextHeaderPage`, then `u32 numHeaders`.
`nextHeaderPage == 0xFFFFFFFF` terminates the chain; page 0 is the database header and is invalid.
`DiskArrayCollection::getDiskArray(idx)` addresses header `idx` as page `idx / 255`, slot
`idx % 255`, so every header page except the last must hold exactly 255 headers; Java rejects a
partial non-last page instead of shifting later arrays.
`NUM_PAGE_IDXS_PER_PIP = (4096 - 4) / 4 = 1023`.  A PIP is `u32 nextPipPageIdx` plus 1023 `u32`
array-page indices; its next link is `0xFFFFFFFF` at the end.  Array pages store
`bit_ceil(sizeof(Slot<T>))`-sized aligned records, `4096 / alignedStride` per page.

`SlotHeader` is 32 bytes: `u8 fingerprints[20]` (offset 0), `u32 validityMask` (offset 20),
`u64 nextOvfSlotId` (offset 24).  `SlotEntry<T>` is `{T key; u64 value;}` with the key padded to
eight-byte alignment before the value.  `getSlotCapacity<T>()` is
`min((256 - 32) / sizeof(SlotEntry<T>), 20)`.  For the accepted fixed widths the entry stride is 16
bytes, capacity is 14, the slot record is 256 bytes, and a page holds 16 slots.  `string_t` entries
are 24 bytes, capacity 9; native hash strings additionally need the overflow file handle.

Hash functions (`src/include/function/hash/hash_functions.h`):

```
murmurhash64(x):
  x ^= x >> 32; x *= 0xd6e8feb86659fd93; x ^= x >> 32;
  x *= 0xd6e8feb86659fd93; x ^= x >> 32; return x
combineHashScalar(a,b) = a * 0xbf58476d1ce4e5b9 ^ b
```

Signed integrals hash their two's-complement value; strings hash eight-byte little-endian blocks
with `combineHashScalar`, then zero-extend the final partial block and combine its `murmurhash64`.
Sub-index = `(hash >>> 56) & 0xFF`; fingerprint = `(hash >>> 48) & 0xFF`.
`getPrimarySlotIdForHash` = `hash & ((1<<level)-1)`, promoted to
`hash & ((1<<(level+1))-1)` when below `nextSplitSlotId`.  `(1<<64)-1` is the mask for level 63.

Probe order (`src/storage/index/hash_index.cpp`): if the sub-index header has `numEntries == 0`,
return miss; walk primary slot then `nextOvfSlotId` chain; skip invalid validity bits, mismatched
fingerprints, unequal keys, and invisible values; stop on the first visible match.  Hash indexes
accept the hashable primitives; native ART `ArtPrimaryKeyIndex::validateIndexInfo` accepts
INT8/16/32/64, UINT8/16/32/64, INT128, UINT128, STRING, FLOAT, DOUBLE.  Java stage 10 supports the
fixture-established INT64 primary hash path, and rejects native STRING hash indexes before any slot
decode because the overflow-file layout is not established by the fixture matrix.

## 3. ART geometry and grammar

`src/include/storage/index/art_index_disk_utils.h` defines the tree stream:

```
node := varuint prefixSize
        prefixSize raw bytes
        varuint offsetCount
        offsetCount * varuint rowOffset
        varuint childCount
        childCount * (u8 edge, u64 little-endian childSize, child)
```

The root node begins at the first byte of `startPageIdx`; the logical stream ends exactly at
`treeSize`, not at the end of the allocated pages.  `childSize` is the full serialized size of the
child subtree including that child's own header.  The native serializer writes NODE4/NODE16 children
in their `small.keys` insertion order, not necessarily ascending edge order; NODE48/NODE256 use
ascending byte order.  Java range traversal must therefore read all child edges/sizes for a node and
sort by unsigned edge before descending.

`ArtKey::encode` orders keys as follows (`src/storage/index/art_index.cpp`):

- signed integral/date (physical INT32): sign bit flipped, then big-endian;
- signed INT64: sign bit flipped, then eight-byte big-endian;
- signed INT128: high half sign bit flipped, then high big-endian, low big-endian;
- unsigned integrals: big-endian;
- floats: IEEE bits transformed (`~bits` for negative, `bits ^ signBit` otherwise), big-endian;
- strings: for each UTF-8 byte, emit a `1` escape byte before a byte 0 or 1, then the byte; append a
  final 0 terminator.  Equality and ordering compare the resulting byte sequences as unsigned
  lexicographic sequences with length ordering.

`collectDiskRange` visits disk children in serialized order (see above, not necessarily ascending
edge order), tests leaf offsets against the lower/upper bounds, and uses the upper bound to prune
subtrees; native capped disk ranges are therefore not key-ordered.  Ladybug4j deliberately returns
key-then-offset order by sorting child edges, and must preserve the exact encoded-byte ordering,
not Java `String` ordering.

`ArtPrimaryKeyIndex::rangeScan` returns no rows when a bound vector is present but its value is
null (`ArtKey::encode` yields an empty key); only an absent bound vector is unbounded.

Native rejects a NUL character in a string value (`Null character not allowed`, observed with the
released v0.21.1 CLI), so `0x01` is the only escaped byte a stored ART string key can carry.  Every
encoded key is at least one byte, so native never stores row offsets on the root node: a one-key
tree is an empty root with one leaf child.  The fixture `Escaped.escapedValue` and `Lone.loneValue`
indexes cover both facts.

`ArtPrimaryKeyIndexStorageInfo` current form is `{u32 startPageIdx, u32 numPages, u64 treeSize}`.
The v0.21.1 `ArtPrimaryKeyIndexStorageInfo::deserialize` reads only that 16-byte form; a
`startPageIdx` of `INVALID_PAGE_IDX` selects the in-memory entry path.  The legacy 0.17
variable-length entry-list buffer is not a v0.21.1 layout; Java keeps any non-16-byte ART buffer
opaque and unselectable rather than guessing.

## 4. Benchmark declarations and visibility

The benchmark schema in `benchmark/harness/workload/schema-generation/schema.cypher` declares
INT64 primary keys; `build_graph.py` creates secondary ART indexes for
`Place.name`, `Tag.name`, `Person.firstName`, `Person.lastName`, `Person.birthday`, and
`Comment.length`.  `Person.birthday` is a `DATE` with physical type INT32.  Every node table also
carries the builtin `_PK` HASH index.  The six secondary index declarations are non-primary, so
their `IndexConstraintType` is `SECONDARY_NON_UNIQUE` and equal-key offsets must be preserved.

Native visibility is `NodeTable::isVisibleNoLock(transaction, offset)` and is passed into every
lookup as `visible_func`; an index entry is returned only when the predicate accepts its row
offset.  Java index APIs take the same predicate (backed by `CommittedVisibility` through
`NodeTable.isVisible`) and apply it before publishing an offset, while checking the decoded table
cardinality first so an impossible offset is an error rather than a hidden row.

## 5. Fixture-confirmed facts

The released v0.21.1 oracle produced the fixture database:
`INT64` primary hash records are 8-byte storage info, two header pages, 512 disk arrays, 1023-entry
PIPs, 16-byte entries, and 256-byte aligned slots.  The six ART secondary indexes use the 16-byte
tree info form.  A deliberately colliding primary-key set in the `Chain` table produces primary
slots with overflow chains; a 400-row Person table produces multi-node ART trees, duplicate
secondary keys, and null keys; the largest tree (`personBirthday`, 2569 bytes) still fits in one
page, so no committed ART tree crosses a page boundary and page-crossing reads are covered by a
synthetic two-page tree in `ArtIndexMultiPageTest`.  The empty table's ART tree is the three-byte
empty root.  The fixture manifest records these required cases and the decoder's ordered
key-to-offset facts.