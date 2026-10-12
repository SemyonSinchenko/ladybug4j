# Ladybug WAL and Database Format — Reverse-Engineering Specification

**Status:** analysis draft, not yet a normative interoperability standard  
**Source baseline:** Ladybug commit `213d9036b32aa9efb48be6af607e1d6a18459cbd` (`v0.21.2-103-g213d9036b`)  
**Write version at this commit:** storage version 48 (`project(... VERSION 0.22.0)` maps to 48)  
**Default build geometry:** little-endian LP64, 4 KiB pages, 2,048-row execution vectors, 131,072-row node groups

> **Roadmap warning:** this document is not normative for the initial OpenSpec target, which is Ladybug tag `v0.21.1`, storage version 47. It is a reverse-engineering reference only. Every primitive, enum, record, header, metadata, index, codec, owner trailer, and checkpoint rule must be re-derived from `v0.21.1` and golden fixtures before implementation or compatibility claims.

This document covers the native database file, active/frozen WALs, and checkpoint shadow files because binary compatibility requires all three. It distinguishes facts directly established by the source from areas where a Java implementation must still generate golden files and port transitive serializers.

## 1. Compatibility statement

Ladybug does not define a platform-neutral wire protocol. Its serializer writes native C++ values with `sizeof(T)` and no endian conversion. Consequently, compatibility is with a **specific build family**, not merely with a database version number.

A compatible Java reader/writer shall initially target:

- little-endian machines;
- the normal non-`DESER_DEBUG` build;
- 1-byte `bool` and the explicitly sized enum underlyings used by this source;
- the default CMake page and group sizes;
- one declared Ladybug source commit and storage version.

It shall reject, rather than guess at, unsupported storage versions, unknown WAL record types, impossible lengths, out-of-range page references, and checksum-mode mismatches.

> **Important:** the layout below is sufficient to build an independent WAL framing/parser and a database inspector. Full read/write compatibility also requires exact ports of `CatalogEntry`, `BoundAlterInfo`, `LogicalType`, `Value`, table metadata, index metadata, and every compression codec. Those transitive formats are source-defined and are not all flattened into this document.

## 2. Source of truth

The most relevant source files are:

- serialization: `src/include/common/serializer/{serializer,deserializer}.h`;
- WAL framing: `src/storage/wal/{wal,wal_record,local_wal}.cpp`;
- WAL records: `src/storage/wal/records/*.cpp` and `src/storage/wal/typespec/records/*.tsp`;
- checksum framing: `src/storage/wal/{checksum_reader,checksum_writer}.cpp`;
- recovery: `src/storage/wal/wal_replayer.cpp`;
- data header: `src/storage/database_header.cpp`;
- checkpoint protocol: `src/storage/checkpointer.cpp` and `docs/checkpoint_recovery.md`;
- shadow file: `src/storage/shadow_file.cpp`;
- metadata/table serialization: `src/storage/storage_manager.cpp` and `src/storage/table/*.cpp`.

When this document and the pinned source disagree, the pinned source and golden-byte tests win.

## 3. Primitive encoding

The normal serializer is concatenation only: no alignment padding is added by `Serializer` itself.

| C++ value | Normal-build bytes | Java decoding |
|---|---:|---|
| `uint8_t`, enum with `: uint8_t`, `bool` | 1 | unsigned byte; valid bool writers emit 0 or 1 |
| `uint16_t` | 2 | little-endian unsigned short |
| `uint32_t`, `page_idx_t`, `column_id_t`, `idx_t` | 4 | little-endian int, interpreted unsigned where needed |
| `uint64_t`, IDs, offsets, counts | 8 | little-endian long |
| `float`, `double` | 4, 8 | raw IEEE-754 bits, little-endian |
| `int128_t` / `uuid` | 16 | `low: u64`, then `high: i64` |
| `string` | `8 + n` | `u64 byteLength`, then exactly `n` bytes; source treats bytes as a C++ string, generally UTF-8 but the generic serializer does not enforce it |
| `vector<T>` | `8 + payload` | `u64 count`, then each element |

`writeDebuggingInfo()` emits nothing in normal release builds. A `DESER_DEBUG` build emits each debug key as an encoded string and is a different binary format.

All length arithmetic must be checked for overflow and against the containing frame/file before allocation.

## 4. File family and paths

For database path `<db>`:

| Path | Purpose |
|---|---|
| `<db>` | page-oriented durable database |
| `<db>.wal` | active append-only WAL |
| `<db>.wal.checkpoint` | WAL frozen by rename while a checkpoint is materialized |
| `<db>.shadow` | copy-on-write pages for an in-progress checkpoint |
| checkpoint intent/apply lock paths | coordination only; not persistent database content |

Graphs can have their own data/WAL/shadow family. Partition-child data files have their own data/shadow files but use the main database WAL for logical changes.

## 5. WAL top-level grammar

In pseudo-ABNF, where integers are native little-endian:

```text
wal                = wal_header record*
wal_header         = uuid checksum_enabled [object_checksum]
record             = u64(record_body_length) record_body [object_checksum]
record_body        = u8(record_type) type_payload [owner_trailer]
owner_trailer      = string(owner_catalog_name)
object_checksum    = u64
uuid               = u64(low) i64(high)
checksum_enabled   = u8             ; 0 false, non-zero is read as true
```

The header and every record are separate checksum objects. If checksums are enabled, the checksum follows the exact bytes of that object:

- header checksum covers the 17-byte `uuid + flag` header;
- record checksum covers `u64 length + record_body`, not merely `record_body`;
- the checksum field does not include itself.

With checksums disabled there are no checksum fields.

### 5.1 Checksum algorithm

The algorithm comes from DuckDB and is defined by `src/common/checksum.cpp`.

```text
result = 5381
for every native little-endian u64 word x:
    result ^= x * 0xbf58476d1ce4e5b9  (mod 2^64)
for trailing 1..7 bytes:
    result ^= MurmurHash64A-style remainder with
              M=0xc6a4a7935bd1e995, seed=0xe17a1465, R=47
```

A Java port shall reproduce unsigned 64-bit wraparound exactly. Golden tests are mandatory; this prose is not a substitute for porting the 50-line function literally.

### 5.2 Record boundary and owner trailer

`record_body_length` excludes its own 8-byte field and excludes the optional checksum. It includes the type byte, payload, and (for current bundle format 2 records) owner trailer.

Current records end in `ownerCatalogName`, encoded as a regular string. Empty means the main catalog. Older records have no trailer. The C++ reader distinguishes the two by bytes remaining in the length-delimited body, not by a WAL-wide version field.

A reader shall reject:

- owner length extending past the record frame;
- NUL bytes in the owner name;
- bytes remaining after a decoded owner trailer;
- a record body whose declared length extends past the file/object checksum.

## 6. WAL record types and payloads

The first byte of every body is the record type.

| Value | Name | Payload after type byte |
|---:|---|---|
| 0 | `INVALID` | never valid |
| 1 | `BEGIN_TRANSACTION` | empty |
| 2 | `COMMIT` | empty |
| 13 | `COPY_TABLE` | `tableID: u64` |
| 14 | `CREATE_CATALOG_ENTRY` | polymorphic `CatalogEntry`; `isInternal: bool` |
| 15 | `CREATE_INDEX` | polymorphic index `CatalogEntry`; `IndexInfo`; `treeSize: u64`; `treeBytes[treeSize]` |
| 16 | `DROP_CATALOG_ENTRY` | `entryID: u64`; `entryType: u8` |
| 17 | `ALTER_TABLE_ENTRY` | `BoundAlterInfo`; optional/current `addedRelTableOID: u64` |
| 18 | `UPDATE_SEQUENCE` | `sequenceID: u64`; `kCount: u64` |
| 19 | `UPDATE_SEQUENCE_NAMED` | previous two fields; `sequenceName: string` |
| 30 | `TABLE_INSERTION` | `tableID: u64`; `tableType: u8`; `numRows: u64`; `numVectors: u32`; `ValueVector` repeated |
| 31 | `NODE_DELETION` | `tableID: u64`; `nodeOffset: u64`; `pkVector: ValueVector` |
| 32 | `NODE_UPDATE` | `tableID: u64`; `columnID: u32`; `nodeOffset: u64`; `propertyVector: ValueVector` |
| 33 | `REL_DELETION` | `tableID: u64`; source, destination and relationship-ID `ValueVector`s |
| 34 | `REL_DETACH_DELETE` | `tableID: u64`; `direction: u8`; source-node `ValueVector` |
| 35 | `REL_UPDATE` | `tableID: u64`; `columnID: u32`; source, destination, rel-ID and property `ValueVector`s |
| 100 | `LOAD_EXTENSION` | `path: string` |
| 254 | `CHECKPOINT` | optional/current `bundleFormatVersion: u64` |

Every current record then has the owner trailer described above.

### 6.1 Alter payload

`BoundAlterInfo` begins with:

```text
alterType: u8
 tableName: string
 variant payload selected by alterType
```

Known variants are add/drop/rename property, comment, rename table, set sorted-by, and add/drop FROM-TO connection. The exact variant sequence is in `alter_table_entry_record.cpp`. `SET_SORTED_BY` contains a `u64` property count, repeated `(string name, bool ascending)`, `bool csr`, and `u64 csrChangeEpoch`.

The current reader only consumes `addedRelTableOID` when at least 16 bytes remain in the frame. This deliberately leaves room for the 8-byte empty owner-string length. A port must preserve this historical rule.

### 6.2 ValueVector payload

```text
logical_type
num_values: u64                     ; must be <= 2048 for the default compatible build
is_null[num_values]: u8             ; one byte per value, not an Arrow bitmap
value[num_values]: Value
```

Only selected positions are serialized, and deserialization recreates an unfiltered vector. Every `Value` redundantly includes:

```text
logical_type
is_null: u8
children_size: u64
physical-value-or-recursive-children
```

Strings are regular length-prefixed strings. Nested LIST/ARRAY/STRUCT values recursively serialize `children_size` values. Fixed physical values use their native struct representation; notably `internalID_t` is `offset:u64, tableID:u64`, and `int128_t` is low then high.

`LogicalType` begins with `logicalTypeID:u8`, `physicalTypeID:u8`, `category:u8`, followed by type-specific metadata (child type, array length, struct fields, decimal precision/scale, or UDT name). Numeric enum values are fixed in `src/include/common/types/types.h` and shall be copied into a compatibility module, never inferred from Arrow ordinals.

## 7. Transaction and durability semantics

A non-empty local transaction WAL is:

```text
BEGIN_TRANSACTION
mutation-or-DDL-record+
COMMIT
```

The local bytes are appended atomically under the shared WAL mutex. Commits receive an in-process sequence number. One thread performs `flush + fsync`; concurrent committers may group behind that sync. A commit is acknowledged only when its sequence is covered by a successful sync. Failure poisons the WAL and blocks further writes until restart.

Recovery first performs a dry parse. For an ordinary WAL, the replay boundary is the byte offset immediately after the **last fully decoded COMMIT**. A malformed or torn tail is ignored when non-strict replay is configured; strict mode throws. Records after the last commit are not replayed. The WAL is truncated to the accepted boundary after replay.

A `CHECKPOINT` record is different: it must be the final record. It commits the associated shadow-page bundle; it is not dispatched as a normal transaction record.

## 8. Checkpoint protocol

Current `bundleFormatVersion` is 2.

1. Rename an existing active WAL to `.wal.checkpoint` when necessary.
2. Materialize changed database pages into shadow files.
3. Flush and sync all main/graph/partition shadow files; sync their parent directory where supported.
4. Append and sync final `CHECKPOINT(2)` to the controlling WAL. **This is the commit point.**
5. Copy shadow pages into their target data files and sync them.
6. Truncate, sync, unlink WAL files; sync parent directories.
7. Remove shadow files.

Before step 4, recovery discards uncommitted shadows and replays committed WAL transactions. At or after step 4, recovery must apply the shadows. Applying is idempotent.

Bundle versions:

- 0: no version field; legacy ownership rules;
- 1: checkpoint-bundle sentinel/ownership format, older record encoding;
- 2: owner trailers and named sequence records;
- greater than 2: reject without deleting recovery artifacts.

## 9. Shadow file format

Default page size is 4,096 bytes.

```text
page 0: native ShadowFileHeader struct, remainder unspecified/zero in typical output
pages 1..N: complete 4 KiB replacement pages
at offset (N + 1) * 4096:
    recordCount: u64                 ; must equal N
    repeated N times:
        originalFileIdx: u32
        originalPageIdx: u32
```

`ShadowFileHeader` is copied as a native C++ struct, not member-serialized:

```text
uuid databaseID
u32  numShadowPages
native alignment padding
uuid ownerDatabaseID
```

On the target LP64 ABI this is expected to be 48 bytes (owner UUID at offset 32), but a Java implementation shall confirm `sizeof` and `offsetof` using a C++ fixture. This is one of the format's explicit ABI dependencies.

Current bundle shadows use `CHECKPOINT_BUNDLE_DATABASE_ID` (`low=UINT64_MAX`, `high=INT64_MAX`) in `databaseID`. `ownerDatabaseID` identifies the database controlling the bundle. Recovery also locates the last replacement for database page 0, parses that replacement as a database header, and requires its real database ID to match before writing any target page.

Every target page must be below the committed header's `dataFileNumPages` and configured maximum. A shadow without a database-header replacement is invalid.

## 10. Main database file

The main file is an array of fixed-size pages. Page 0 is the database header. Catalog, metadata, index, column, dictionary, CSR-header, and free-space content live in allocator-owned page ranges.

### 10.1 Page-zero header, normal build

The serialized prefix is contiguous and currently is:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 4 | ASCII `LBUG` |
| 4 | 8 | `storageVersion: u64` |
| 12 | 4 | catalog range start page (`u32`) |
| 16 | 4 | catalog range page count (`u32`) |
| 20 | 4 | metadata range start page (`u32`) |
| 24 | 4 | metadata range page count (`u32`) |
| 28 | 16 | database UUID (`low:u64`, `high:i64`) |
| 44 | 1 | header format version, currently 2 |
| 45 | 4 | `dataFileNumPages: u32` |

The remaining page bytes are not part of this serialized structure. `INVALID_PAGE_IDX` is `0xffffffff`; an invalid start plus zero pages means no range.

The source comment says the final extension is “9 bytes,” but `dataFileNumPages` is currently a `page_idx_t` (`uint32_t`), making the actual extension 5 bytes. Golden output and the C++ type definition, not that comment, must drive an implementation.

Storage versions accepted by this commit are 40 through 48. Versions 41–48 add catalog/statistics fields; the main header shape is not a complete schema version for every transient file.

### 10.2 Catalog and metadata streams

The catalog range is a serialized object graph rooted at `Catalog::serialize`. It contains schema/catalog entries and their IDs. The metadata range is:

```text
u64 numNodeTables
repeat:
    u64 tableID
    NodeTable metadata
u64 numRelGroups
repeat:
    u64 relGroupID
    u64 numInnerRelTables
    repeat:
        RelTableCatalogInfo
        RelTable metadata
FreeSpaceManager metadata
```

Tables ultimately serialize node-group collections, node groups, chunked groups, column chunks, column segment metadata, MVCC version information, and index storage information. This stream contains page references to separately stored column/index pages.

A metadata serializer writes objects sequentially across page boundaries. It allocates a contiguous page range before serializing the free-space manager so that the manager accounts for its own pages.

### 10.3 Table geometry and column pages

Default geometry:

- page: 4 KiB;
- execution vector: 2,048 rows;
- node group: 131,072 rows;
- chunked node-group capacity: 2,048 rows;
- relationship adjacency: CSR by bound-node group, with separate forward/backward storage as configured.

A `ColumnChunkMetadata` is:

```text
startPageIdx: u32
numPages: u32
numValues: u64
CompressionMetadata
```

Compression types are `UNCOMPRESSED=0`, `INTEGER_BITPACKING=1`, `BOOLEAN_BITPACKING=2`, `CONSTANT=3`, and `ALP=4`. Constant chunks may consume zero data pages. Strings/lists/structs add child chunks, dictionaries, offsets, data and null columns. Exact codec bit layouts must be ported from `src/storage/compression` and `src/storage/table/*column*`; Arrow encoding is not the native database encoding.

## 11. Database/WAL identity rules

The data header UUID is the durable database identity. A normal WAL header must match it. Legacy checkpoint formats have narrowly scoped exceptions described in `docs/checkpoint_recovery.md`; these exceptions must not be generalized.

A standalone graph must refuse to apply or discard a pending checkpoint bundle owned by another database. Error paths must leave the WAL and shadow artifacts untouched: after the checkpoint commit point they can hold the only durable copy of committed pages.

## 12. Required Java safety limits

Before allocation or mutation, check:

- WAL record length <= remaining file bytes minus checksum;
- string/vector/tree counts fit Java arrays and configured recovery limits;
- ValueVector count <= target vector capacity;
- page ranges do not overflow 32-bit page indices or file extent;
- shadow page count and record count agree;
- every target page is within `dataFileNumPages` and `max_db_size`;
- checkpoint marker is final;
- transaction nesting is valid (`BEGIN … COMMIT`);
- checksum mode is read from each WAL's own header where Ladybug does so.

Do not memory-map and mutate a database before the full WAL/shadow recovery decision has been validated.

## 13. Interoperability test plan

Binary compatibility is accepted only after bidirectional golden tests against the pinned native build.

1. **Primitive fixtures:** every integer width, enums, bool, strings, UUIDs, logical types and Values.
2. **WAL framing matrix:** checksums on/off; empty/non-empty owner; every record type; legacy no-owner records; unknown/truncated/corrupt records.
3. **Recovery matrix:** torn header, torn record, tail after last commit, final/non-final checkpoint, active plus frozen WAL, missing shadow, repeated shadow apply.
4. **Database fixtures:** empty DB and one table per physical/logical type, compression mode, nullable state, nested type, index type, both relationship directions.
5. **Cross-write tests:** native writes → Java reads/replays/checkpoints → native opens; then reverse the writer order.
6. **Crash injection:** terminate between every ordered checkpoint step and assert the same committed state after both native and Java recovery.
7. **Version corpus:** at least one fixture for each supported storage version; never “upgrade” by merely changing the header version.

A useful first deliverable is a read-only `lbug-format` inspector that emits parsed offsets and validates checksums/IDs without replaying. Enable Java writes only after its output is byte-for-byte correlated with native fixtures.

## 14. Open questions before claiming full compatibility

- Confirm native ABI offsets/sizes for every directly copied struct, especially `ShadowFileHeader`.
- Inventory all `CatalogEntry` variants and version-gated fields for storage versions 40–48.
- Flatten `IndexInfo`, hash-index/ART storage, `CompressionMetadata`, ALP metadata, nested chunks, CSR chunks and MVCC version streams into generated schema definitions.
- Decide whether the Java implementation supports only default CMake geometry or records geometry out of band and rejects mismatches.
- Add an explicit compatibility manifest (source commit, storage version, page size, vector capacity, node-group size, checksum mode) to the Java test corpus, since the Ladybug file itself does not encode all build-time geometry.
