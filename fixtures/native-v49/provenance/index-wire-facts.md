# Native wire facts for native indexes (verified at git tag v0.22.1 of ladybug/)

All facts below were read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in
the `ladybug/` checkout; paths are relative to `ladybug/` and line numbers are at `v0.22.1`. The
fixture database `fixtures/native-v49/indexes/index-db` was produced by the released `lbug_cli`
v0.22.1 binary and decoded independently by `tools/index-reference-decoder.py`.

Compared with `v0.21.1`: the hash index on-disk layout (`hash_index_header.h`,
`hash_index_slot.h`, `PrimaryKeyIndexStorageInfo`, the hash and fingerprint functions), the disk
array, PIP, and overflow layouts, and the ART tree grammar (`art_index_disk_utils.h`,
`art_index_disk.cpp`, `art_index.h`) are byte-identical. Two read-path behaviors changed: the ART
storage-info dispatch (section 3) and the STRING-key hash lookup, which also probes the pre-0.21
positions (section 2). Writer-only changes: hash slot pages now go through the shadow file
(`src/storage/index/hash_index.cpp:540-544`, `:579-584`, `bypassShadowing = false`), and disk
arrays and overflow files gained load-time bounds checks (`src/storage/disk_array.cpp:55-99`,
`src/storage/overflow_file.cpp:243-250`).

## 1. Index declarations

`src/include/storage/index/index.h:51-58` (serialization in `src/storage/index/index.cpp:27-35`)
defines `IndexInfo`:

```
std::string name;
std::string indexType;
table_id_t tableID;              // u64
std::vector<column_id_t> columnIDs;   // u64 count, u32 elements
std::vector<PhysicalTypeID> keyDataTypes; // u64 count, u8 elements
bool isPrimary;                  // one byte
bool isBuiltin;                  // one byte
```

`IndexConstraintType` is `PRIMARY = 0`, `SECONDARY_NON_UNIQUE = 1` (`index.h:24-27`).
`IndexDefinitionType` is `BUILTIN = 0`, `EXTENSION = 1` (`index.h:29-32`).

`StorageManager` registers `HASH` (`PrimaryKeyIndex::getIndexType`) and `ART`
(`ArtPrimaryKeyIndex::getIndexType`) (`src/storage/storage_manager.cpp:77-78`). Both registered
`IndexType`s carry `IndexConstraintType::PRIMARY` (`src/include/storage/index/hash_index.h:568`,
`src/include/storage/index/art_index.h:117`); the per-index `IndexInfo.isPrimary` flag still
distinguishes the builtin primary index from a non-primary ART index. `CREATE ART INDEX` is
allowed on a non-primary property, while any other index type is restricted to primary keys
(`src/binder/bind/bind_ddl.cpp:511-518`). This is why the benchmark's six ART secondary indexes are
valid even though both registered index types name PRIMARY: the validator checks the per-index
flag, not the registry constraint alone.

Catalog side: `IndexCatalogEntry` stores `indexType`, `tableID`, user `indexName`, property IDs,
and an opaque aux buffer (`src/catalog/catalog_entry/index_catalog_entry.cpp:50-63`). The catalog
entry's own name is the internal `std::format("{}_{}", tableID, indexName)`
(`src/include/catalog/catalog_entry/index_catalog_entry.h:63,68`); the user name is
`IndexCatalogEntry::indexName` and is also the per-table `IndexInfo.name`. The builtin `_PK` index
has no catalog entry. Cross-checking must therefore compare table ID, property/column ID, and type,
and must take the user name from the catalog payload rather than comparing raw catalog names.

Storage-info buffers:

- `PrimaryKeyIndexStorageInfo` serializes exactly two `page_idx_t` values (`firstHeaderPage`,
  `overflowHeaderPage`; `hash_index.h:347-349`, read at `hash_index.cpp:511-519`), 8 bytes total.
  `INVALID_PAGE_IDX` is `0xFFFFFFFF`. An empty on-disk primary hash index may carry two invalid
  page indices and no slot pages.
- `ArtPrimaryKeyIndexStorageInfo::serialize` (`src/storage/index/art_index.cpp:288-306`) writes the
  tree form `u32 startPageIdx`, `u32 numPages`, `u64 treeSize`, 16 bytes total (`:302-304`). A
  zero-entry ART tree serializes a root empty node whose `treeSize` is 3 bytes (three zero
  varuints; fixture `Empty.emptyValue`), and an empty hash index may carry no header pages at all.
  The other form is the 0.17 entry list of section 3.

## 2. Hash geometry and lookup

Constants from `src/include/common/constants.h:94-96` and
`src/include/storage/index/hash_index_utils.h:17-27`:

- page size 4096; `NUM_HASH_INDEXES = 256`; `NUM_HASH_INDEXES_LOG2 = 8`;
- `INDEX_HEADER_PAGES = 2`; `INDEX_HEADERS_PER_PAGE = 4096 / 32 = 128` (`hash_index_utils.h:20-22`);
- disk-array collection starts at `firstHeaderPage + 2` (`hash_index.cpp:580-584`);
- the collection must expose exactly `2 * 256 = 512` arrays: primary arrays `0..255`, overflow
  arrays `256..511` (created at `hash_index.cpp:546-548`, count checked at `:586-591`);
- `SlotHeader::FINGERPRINT_CAPACITY = 20` (`src/include/storage/index/hash_index_slot.h:27`);
  `SLOT_CAPACITY_BYTES = 256` (`constants.h:94`).

`HashIndexHeaderOnDisk` (`src/include/storage/index/hash_index_header.h:10-18`) is 32 bytes:

```
u64 nextSplitSlotId;         // offset 0
u64 numEntries;              // offset 8
u64 firstFreeOverflowSlotId; // offset 16, INVALID = UINT64_MAX
u8  currentLevel;            // offset 24
u8  padding[7];              // offset 25
```

`HashIndexHeader::validateOnDisk` (`hash_index_header.h:38-50`) accepts `currentLevel <= 63`
(`MAX_CURRENT_LEVEL`, `:24`) and requires `nextSplitSlotId < (1ull << currentLevel)`. `HashIndex`
construction (`hash_index.cpp:55-79`) additionally rejects
`numEntries > primarySlots * slotCapacity + overflowSlots * slotCapacity`, rejects a nonempty index
with fewer primary slots than `1 << currentLevel`, and rejects
`nextSplitSlotId > numPrimarySlots - (1 << currentLevel)`. An empty index may have
`numEntries == 0 && numPrimarySlots == 0` with level 1 and nextSplit 0.

`DiskArrayHeader` (`src/include/storage/disk_array.h:29-35`) is 16 bytes: `u64 numElements`,
`u32 firstPIPPageIdx`, `u32 padding`. `DiskArrayCollection::HeaderPage`
(`src/include/storage/disk_array_collection.h:17-28`) holds `(4096 - 4 - 4) / 16 = 255` headers,
then `u32 nextHeaderPage`, then `u32 numHeaders`. `nextHeaderPage == 0xFFFFFFFF` terminates the
chain; page 0 is the database header and is invalid. `DiskArrayCollection::getDiskArray(idx)`
(`:65-78`) addresses header `idx` as page `idx / 255`, slot `idx % 255`, so every header page
except the last must hold exactly 255 headers; Java rejects a partial non-last page instead of
shifting later arrays. `NUM_PAGE_IDXS_PER_PIP = (4096 - 4) / 4 = 1023` (`disk_array.h:26-27`). A PIP
is `u32 nextPipPageIdx` plus 1023 `u32` array-page indices (`disk_array.h:50-58`); its next link is
`0xFFFFFFFF` at the end. At `v0.22.1` native rejects a PIP chain with a cycle and array-page
indices beyond the PIP capacity or the file at load (`disk_array.cpp:55-68`, `:80-99`). Array pages
store `bit_ceil(sizeof(Slot<T>))`-sized aligned records, `4096 / alignedStride` per page.

`SlotHeader` is 32 bytes: `u8 fingerprints[20]` (offset 0), `u32 validityMask` (offset 20),
`u64 nextOvfSlotId` (offset 24) (`hash_index_slot.h:50-52`). `SlotEntry<T>` is
`{T key; u64 value;}` with the key padded to eight-byte alignment before the value (`:56-71`).
`getSlotCapacity<T>()` is `min((256 - 32) / sizeof(SlotEntry<T>), 20)` (`:74-77`). For the
accepted fixed widths the entry stride is 16 bytes, capacity is 14, the slot record is 256 bytes,
and a page holds 16 slots. `string_t` entries are 24 bytes, capacity 9; native hash strings
additionally need the overflow file handle.

Hash functions (`src/include/function/hash/hash_functions.h`):

```
murmurhash64(x):                                   (:20-28)
  x ^= x >> 32; x *= 0xd6e8feb86659fd93; x ^= x >> 32;
  x *= 0xd6e8feb86659fd93; x ^= x >> 32; return x
combineHashScalar(a,b) = a * 0xbf58476d1ce4e5b9 ^ b (:31)
```

Signed integrals hash their two's-complement value; strings hash eight-byte little-endian blocks
with `combineHashScalar`, then zero-extend the final partial block and combine its `murmurhash64`
(`hash_functions.h:140-160`, explicit `unsigned char` cast at `:155`).
Sub-index = `(hash >>> 56) & 0xFF` (`getHashIndexPositionForHash`, `hash_index_utils.h:100-102`);
fingerprint = `(hash >>> 48) & 0xFF` (`:86-89`). `getPrimarySlotIdForHash` (`:91-98`) =
`hash & ((1<<level)-1)`, promoted to `hash & ((1<<(level+1))-1)` when below `nextSplitSlotId`.
`(1<<64)-1` is the mask for level 63.

Probe order (`HashIndex::lookupInPersistentIndex` and `probeSlotChain`, `hash_index.h:181-230`;
slot match at `:234-246`): if the sub-index header has `numEntries == 0`, return miss; walk primary
slot then `nextOvfSlotId` chain; skip invalid validity bits, mismatched fingerprints, unequal keys,
and invisible values; stop on the first visible match.

Changed at `v0.22.1` (no storage-version gate; layout unchanged): a lookup of a STRING key that
misses at its current position also probes the positions the pre-0.21 string hash would have
chosen. `hashStringPre021` (`hash_index_utils.h:64-84`) equals the current string hash except that
the trailing `size % 8` bytes are widened through plain `char` (`:80-82`), which sign-extends bytes
`>= 0x80` on x86-64; it differs from the current hash only for keys whose trailing partial block
holds such a byte. The lookup then runs in two steps:
1. Within the current sub-index, when the legacy hash differs from the current hash, the legacy
   slot chain is probed with the same byte-equal, visibility-checked match. A hit throws the
   stable `RuntimeException` "Detected a stale string primary-key hash index entry (issue #1092):
   ..." (`hash_index.h:194-212`).
2. In `PrimaryKeyIndex::lookup` (`hash_index.h:410-432`), when the current sub-index misses and the
   legacy sub-index (`getLegacyHashIndexPosition`, `hash_index_utils.h:108-114`) differs from the
   current one, the full lookup of step 1 runs in the legacy sub-index; a hit at the current hash
   there returns the row.
Insertions refuse a key that is already present at its legacy sub-index (`hash_index.h:456-474`,
`:486-508`); writers still place keys by the current hash only. A file whose STRING index was first
built by `<= 0.20.x` and later restamped by a newer checkpoint can therefore hold keys only the
legacy probe finds.

Hash indexes accept the hashable primitives; native ART `ArtPrimaryKeyIndex::validateIndexInfo`
(`art_index.cpp:518-542`) accepts INT8/16/32/64, UINT8/16/32/64, INT128, UINT128, STRING, FLOAT,
DOUBLE. Ladybug4j decodes the native slots of the fixture-established INT64 primary hash path
only. It does not decode native STRING hash slots, because the overflow-file layout is not
established by the fixture matrix: a STRING primary key is served by a rebuilt (`I0`) index
(`storage/.../IndexMetadataReader.java`, "native STRING hash overflow layout is not established").
The legacy probe of `v0.22.1` therefore never reaches native slots in Ladybug4j today
(`indexes/index-db` carries the STRING primary hash index `StringPk._PK`, built at the current
hash).

## 3. ART geometry and grammar

`src/include/storage/index/art_index_disk_utils.h:199-232` (`readArtDiskNodeHeader`,
`skipArtDiskTree`) defines the tree stream:

```
node := varuint prefixSize
        prefixSize raw bytes
        varuint offsetCount
        offsetCount * varuint rowOffset
        varuint childCount
        childCount * (u8 edge, u64 little-endian childSize, child)
```

The root node begins at the first byte of `startPageIdx`; the logical stream ends exactly at
`treeSize`, not at the end of the allocated pages. `childSize` is the full serialized size of the
child subtree including that child's own header. The native serializer writes NODE4/NODE16 children
in their `small.keys` insertion order, not necessarily ascending edge order; NODE48/NODE256 use
ascending byte order. Java range traversal must therefore read all child edges/sizes for a node and
sort by unsigned edge before descending.

`ArtKey::encode` (`src/storage/index/art_index.cpp:261-286`) orders keys as follows (helpers at
`:29-77`):

- signed integral/date (physical INT32): sign bit flipped, then big-endian (`appendIntegral`, `:39-47`);
- signed INT64: sign bit flipped, then eight-byte big-endian;
- signed INT128: high half sign bit flipped, then high big-endian, low big-endian (`:59-66`);
- unsigned integrals: big-endian;
- floats: IEEE bits transformed (`~bits` for negative, `bits ^ signBit` otherwise), big-endian (`:49-57`);
- strings: for each byte, emit a `1` escape byte before a byte 0 or 1, then the byte; append a
  final 0 terminator (`appendString`, `:68-77`). Equality and ordering compare the resulting byte
  sequences as unsigned lexicographic sequences with length ordering.

`collectDiskRange` (`art_index.cpp:945`) visits disk children in serialized order (see above, not
necessarily ascending edge order), tests leaf offsets against the lower/upper bounds, and uses the
upper bound to prune subtrees; native capped disk ranges are therefore not key-ordered. Ladybug4j
deliberately returns key-then-offset order by sorting child edges, and must preserve the exact
encoded-byte ordering, not Java `String` ordering.

`ArtPrimaryKeyIndex::scanPrimaryKeyRange` (`art_index.cpp:1078-1100`) returns no rows when a bound
vector is present but its value is null (`ArtKey::encode` yields an empty key, `:262-264`;
check at `:1088-1091`); only an absent bound vector is unbounded.

The released v0.22.1 shell rejects a `\u0000` escape ("Null character not allowed",
`tools/shell/embedded_shell.cpp:489-490`); this is the shell's escape decoding, and no engine-side
check was found. The CLI-built fixtures therefore store no NUL string key, and `0x01` is the only
escaped byte their ART string keys carry; the escape grammar above covers a byte 0 as well. Every
encoded key is at least one byte, so native never stores row offsets on the root node: a one-key
tree is an empty root with one leaf child. The fixture `Escaped.escapedValue` and `Lone.loneValue`
indexes cover both facts.

Storage-info forms (`art_index.cpp:288-372`), changed at `v0.22.1` with no storage-version gate:

- `ArtPrimaryKeyIndexStorageInfo::deserialize` (`:358-372`) reads the 16-byte tree form
  `{u32 startPageIdx, u32 numPages, u64 treeSize}` only when the buffer is exactly
  `TREE_INFO_SIZE = 16` bytes (`:312-313`, dispatch at `:360-361`). A `startPageIdx` of
  `INVALID_PAGE_IDX` selects the in-memory path (`:378`).
- A buffer of any other size is the 0.17 entry list: `u64 n; n * (u64 keySize, u8[keySize] key,
  u64 offset)`, 8 bytes when empty and at least 24 otherwise, with no trailing bytes
  (`deserializeEntries`, `:325-356`; comment at `:308-311`: "The storage version does not tell the
  two apart"). The writer emits it when the tree has no page range and the index still holds 0.17
  entries (`:291-301`), so a restamped v49 file can carry it. `v0.21.1` read only the 16-byte form.
- Ladybug4j keeps any non-16-byte ART buffer opaque and refuses the index as unsupported legacy
  entry-list storage rather than decoding it. Fixture: `indexes/negatives/art-entry-list-storage-info`
  (the `Lone.loneValue` storage info rewritten to a well-formed 29-byte one-entry list).

## 4. Benchmark declarations and visibility

The benchmark schema in `benchmark/harness/workload/schema-generation/schema.cypher` declares
INT64 primary keys; `build_graph.py` creates secondary ART indexes for
`Place.name`, `Tag.name`, `Person.firstName`, `Person.lastName`, `Person.birthday`, and
`Comment.length`. `Person.birthday` is a `DATE` with physical type INT32. Every node table also
carries the builtin `_PK` HASH index. The six secondary index declarations are non-primary, so
their `IndexConstraintType` is `SECONDARY_NON_UNIQUE` and equal-key offsets must be preserved.

Native visibility is `NodeTable::isVisibleNoLock(transaction, offset)`
(`src/storage/table/node_table.cpp:900-920`) and is passed into every lookup as `visible_func`; an
index entry is returned only when the predicate accepts its row offset (`hash_index.h:241`). Java
index APIs take the same predicate (backed by `CommittedVisibility` through `NodeTable.isVisible`)
and apply it before publishing an offset, while checking the decoded table cardinality first so an
impossible offset is an error rather than a hidden row.

## 5. Fixture-confirmed facts

The released v0.22.1 oracle produced `indexes/index-db`:
`INT64` primary hash records are 8-byte storage info, two header pages, 512 disk arrays, 1023-entry
PIPs, 16-byte entries, and 256-byte aligned slots. The six ART secondary indexes use the 16-byte
tree info form. A deliberately colliding primary-key set in the `Chain` table produces primary
slots with overflow chains; a 400-row Person table produces multi-node ART trees, duplicate
secondary keys, and null keys; the largest tree (`personBirthday`, 2569 bytes) still fits in one
page, so no committed ART tree crosses a page boundary and page-crossing reads are covered by a
synthetic two-page tree in `ArtIndexMultiPageTest`. The empty table's ART tree is the three-byte
empty root. The fixture manifest (`indexes/index-manifest.json`) records these required cases, the
decoder's ordered key-to-offset facts, and the corrupt negatives under `indexes/negatives/`,
including `art-entry-list-storage-info`. No fixture places a STRING key at a pre-0.21 hash
position.
