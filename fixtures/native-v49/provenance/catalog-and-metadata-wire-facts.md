# Native wire facts for the catalog and metadata sections (verified at git tag v0.22.1 of ladybug/)

Every layout claim below was read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`,
storage version 49) in the `ladybug/` checkout. Paths are relative to `ladybug/`; line numbers are
at `v0.22.1`. Paths that changed between `v0.21.1` and `v0.22.1` say so and give the storage-version
gate; every other path was compared with `git -C ladybug diff v0.21.1 v0.22.1` and its serialized
bytes are unchanged. `version-47-to-49-diff.md` lists every audited path.

All values little-endian, no alignment. Strings: u64 byte length + bytes (`Serializer::serializeValue`
for `std::string`). Vectors/maps: u64 count + elements (`src/include/common/serializer/serializer.h:99-105`
`serializeVectorOfPtrs`, and `serializeVector`/`serializeMap` in the same file). bool: 1 byte,
exactly 0 or 1. C++ `enum class X : uint8_t` serializes as 1 byte. `writeDebuggingInfo` writes
nothing in normal (non-`DESER_DEBUG`) builds.

## Widths (`src/include/common/types/types.h`)
column_id_t=u32, property_id_t=u32, idx_t=u32, row_idx_t=u64, node_group_idx_t=u64,
length_t=u64, sequence_id_t=u64, oid_t=u64 (`:63`), table_id_t=u64 (`:78`), offset_t=u64 (`:86`),
cardinality_t=u64, page_idx_t=u32 (`:33`).

## Catalog section (`Checkpointer::serializeCatalog`, `src/storage/checkpointer.cpp:152` -> `Catalog::serialize`)
`src/catalog/catalog.cpp:808-818`: ten consecutive CatalogSets in order: tables, sequences,
functions, types, indexes, macros, internalTables, internalSequences, internalFunctions, graphs.

CatalogSet (`src/catalog/catalog_set.cpp:270-298`): u64 nextOID; u64 numEntries; entries. Function
entries (scalar, rewrite, aggregate, copy, table, standalone table) and `FOREIGN_TABLE_ENTRY` are
skipped (`:273-281`); only committed, non-deleted entries are written (`:283-286`).
CatalogEntry (`src/catalog/catalog_entry/catalog_entry.cpp:16-25`): u8 type tag; string name;
u64 oid; bool hasParent; kind payload.
Tags (`src/include/catalog/catalog_entry/catalog_entry_type.h:11-32`): NODE_TABLE_ENTRY=0,
REL_GROUP_ENTRY=2, FOREIGN_TABLE_ENTRY=4 (never serialized), SCALAR_MACRO_ENTRY=10,
AGGREGATE_FUNCTION_ENTRY=20, SCALAR_FUNCTION_ENTRY=21, REWRITE_FUNCTION_ENTRY=22,
TABLE_FUNCTION_ENTRY=23, COPY_FUNCTION_ENTRY=25, STANDALONE_TABLE_FUNCTION_ENTRY=26 (never
serialized), SEQUENCE_ENTRY=40, TYPE_ENTRY=41, INDEX_ENTRY=42, GRAPH_ENTRY=50, DUMMY_ENTRY=100.
`CatalogEntry::deserialize` dispatches only tags 0, 2, 10, 40, 41, 42, 50 (`catalog_entry.cpp:42-61`);
every other tag reaches `UNREACHABLE_CODE` (`:62-63`).

### Table prefix (`TableCatalogEntry::serialize`, `src/catalog/catalog_entry/table_catalog_entry.cpp:126-132`) for tags 0 and 2
string comment; PropertyDefinitionCollection (`src/catalog/property_definition_collection.cpp:146-157`) {
  u32 nextColumnID; u32 nextPropertyID;
  std::map<property_id_t, PropertyDefinition> definitions (SORTED std::map): u64 count, per: u32 key + PropertyDefinition;
  unordered_map<property_id_t, column_id_t> columnIDs: u64 count, per: u32 + u32 }
PropertyDefinition (`src/binder/ddl/property_definition.cpp:28-32`): string name; LogicalType;
ParsedExpression defaultExpr.

### Node table payload (`NodeTableCatalogEntry::serialize`, `src/catalog/catalog_entry/node_table_catalog_entry.cpp:76-115`, v49 = all gates open)
string primaryKeyName;
vector<SortedByProperty>: u64 count, per { string propertyName; bool ascending } (`:17-20`);
bool csr; u64 csrChangeEpoch;
string storage;
u8 storageFormat (`src/include/common/enums/storage_format.h:9`, `StorageFormat`: NONE=0,
  ICEBUG_DISK=1, LANCE=2);
bool isPartitioned; if true {
  u8 method (BoundPartitionMethod `src/include/binder/ddl/bound_create_table_info.h:79`: HASH=0,
  RANGE=1, LIST=2); string partitionColumnName;
  u32 partitionColumnID; u64 numPartitions; vector<u64> childTableIDs;
  u64 numListKeys; per { string encodedKey; u64 tableID } } (`:91-104`)
bool isPartitionChild; if true { u64 parentTableID; u64 partitionIndex; string listPartitionKey } (`:106-114`)

Changed at v0.22.1:
- `StorageFormat` gains `LANCE = 2` (`storage_format.h:9`; v0.21.1 had only NONE and ICEBUG_DISK).
  The persisted field is still one u8; only the value domain grew. LANCE is derived from a storage
  string ending in `.lance` only on the pre-v41 upgrade path (`node_table_catalog_entry.cpp:34-35`,
  `rel_group_catalog_entry.cpp:26-27`); otherwise the binder or an extension sets it.
- A partition child appends `std::string listPartitionKey` after `partitionIndex`
  (`node_table_catalog_entry.cpp:110-113`), read only when the storage version is
  `>= STORAGE_VERSION_49` (`:197-200`; constant at `src/include/storage/storage_version_info.h:43`).
  The key is the child-side copy of the parent's encoded LIST key; it is empty (8 zero bytes) for
  HASH children and for the initial unkeyed LIST partition (`:110-112`). The key bytes are the
  value's raw physical encoding, not text: fixed-width keys are their little-endian bytes and
  strings/blobs a length prefix plus raw bytes (`src/processor/partition_routing.cpp:40-44`,
  `encodeListPartitionKey` at `:57`), so the key is not necessarily valid UTF-8. A child's key
  equals the encoded key of the parent's `listPartitionKeys` entry that names it.
  Fixture: `catalog/partition-list-db` (parent `L`, unkeyed child `L_p0`, keyed children `L_p1`
  and `L_p2` with INT64 keys 100 and 200 encoded as `6400000000000000` and `c800000000000000`).

### Rel group payload (`RelGroupCatalogEntry::serialize`, `src/catalog/catalog_entry/rel_group_catalog_entry.cpp:118-141`)
u8 srcMultiplicity (RelMultiplicity MANY=0, ONE=1, `src/include/common/enums/rel_multiplicity.h:9`);
u8 dstMultiplicity;
u8 storageDirection (ExtendDirection FWD=0, BWD=1, BOTH=2, `src/include/common/enums/extend_direction.h:8`);
string storage; bool hasScanFunction (a presence flag only; the scan function's own payload is
  never serialized at v0.22.1 (`:129-132`, a TODO) and the flag gates nothing - the vector,
  storageFormat, and CSR fields always follow);
vector<RelTableCatalogInfo>: u64 count, per { u64 srcTableID; u64 dstTableID; u64 oid;
  u8 srcMultiplicity; u8 dstMultiplicity } (`:49-58`);
u8 storageFormat; bool csrSortedByDest; u64 csrChangeEpoch.
The rel group storageFormat field shares the `StorageFormat` domain above (codes 0-2).

### Macro (SCALAR_MACRO_ENTRY): `ScalarMacroFunction::serialize` (`src/function/scalar_macro_function.cpp:31-41`)
ParsedExpression expression; vector<string> positionalArgs; u64 count defaultArgs, per { string key; ParsedExpression }

### Sequence (SEQUENCE_ENTRY, `src/catalog/catalog_entry/sequence_catalog_entry.cpp:106-121`)
u64 usageCount; i64 currVal; i64 increment; i64 startValue; i64 minValue; i64 maxValue; bool cycle

### Type (TYPE_ENTRY, `src/catalog/catalog_entry/type_catalog_entry.cpp:8-12`): LogicalType frame (below)
### Graph (GRAPH_ENTRY, `src/catalog/catalog_entry/graph_catalog_entry.cpp:12-16`): bool isAnyGraph
### Index (INDEX_ENTRY, `src/catalog/catalog_entry/index_catalog_entry.cpp:50-63`)
string type; u64 tableID; string indexName; vector<u32> propertyIDs; u64 auxBufferSize + raw bytes

## ParsedExpression (`src/parser/expression/parsed_expression.cpp:31-37`)
u8 type (ExpressionType u8); string alias; string rawName; u64 childrenCount + recursive children;
THEN per-type payload (children vector comes BEFORE serializeInternal). Codes from
`src/include/common/enums/expression_type.h:30-50`:
- LITERAL=70: Value frame (`src/include/parser/expression/parsed_literal_expression.h:38`)
- VARIABLE=90: string variableName (`parsed_variable_expression.h:37-39`)
- PROPERTY=60: string propertyName (`parsed_property_expression.h:40-42`)
- FUNCTION=110: bool isDistinct; string functionName; u64 count + vector<string> optionalArguments
  (`src/parser/expression/parsed_function_expression.cpp:24-28`)
- CASE_ELSE=200: optional caseExpr; u64 alternativesCount; per { ParsedExpression when;
  ParsedExpression then }; optional elseExpr (`src/parser/expression/parsed_case_expression.cpp:11-15,45-49`)
- PARAMETER=100 / SUBQUERY=190: serializeInternal = `UNREACHABLE_CODE`
  (`parsed_parameter_expression.h:24`, `parsed_subquery_expression.h:47`) -> never serialized, reject
- any other type: `UNREACHABLE_CODE` in deserialize (`parsed_expression.cpp:71-73`) -> reject
`serializeOptionalValue` (`serializer.h:37-42`) writes bool `value == nullptr`, then the value if non-null.

## Value (`src/common/types/value/value.cpp:797-869`)
LogicalType; bool isNull; u32 childrenSize (`uint32_t`, `src/include/common/types/value/value.h:303`);
then by PHYSICAL type:
BOOL=1, INT64=8, INT32=4, INT16=2, INT8=1, UINT64=8, UINT32=4, UINT16=2, UINT8=1, INT128=16,
DOUBLE=8, FLOAT=4, INTERVAL=16 (raw `interval_t`: i32 months, i32 days, i64 micros,
`src/include/common/types/interval_t.h:37-40`), INTERNAL_ID=16 (u64 offset, u64 table),
UINT128=16, STRING/JSON: string, LIST/ARRAY/STRUCT: childrenSize recursive Values (`:852-858`),
ANY: no payload but isNull must be true, else `UNREACHABLE_CODE` (`:859-864`).

## LogicalType (`src/common/types/types.cpp:752-795`)
u8 logicalID; u8 physicalID; u8 category (TypeCategory INTERNAL=0, UDT=1, `types.h:273`); extra:
- category UDT: string typeName (`types.cpp:96`)
- physical LIST(22): child LogicalType (`:372`)
- physical ARRAY(23): child LogicalType + u64 numElements (`:396-397`)
- physical STRUCT(24): u64 count + per { string name; LogicalType } (`:533`)
- else logical DECIMAL(41): u32 precision; u32 scale (`:347`)
- else nothing (`:782-787`)
LogicalTypeID (`types.h:191-237`): ANY=0,NODE=10,REL=11,RECURSIVE_REL=12,SERIAL=13,BOOL=22,INT64=23,
INT32=24,INT16=25,INT8=26,UINT64=27,UINT32=28,UINT16=29,UINT8=30,INT128=31,DOUBLE=32,FLOAT=33,DATE=34,
TIMESTAMP=35,TIMESTAMP_SEC=36,TIMESTAMP_MS=37,TIMESTAMP_NS=38,TIMESTAMP_TZ=39,INTERVAL=40,DECIMAL=41,
INTERNAL_ID=42,UINT128=43,STRING=50,BLOB=51,LIST=52,ARRAY=53,STRUCT=54,MAP=55,UNION=56,POINTER=58,
UUID=59,JSON=60.
PhysicalTypeID (`types.h:239-267`): ANY=0,BOOL=1,INT64=2,INT32=3,INT16=4,INT8=5,UINT64=6,UINT32=7,
UINT16=8,UINT8=9,INT128=10,DOUBLE=11,FLOAT=12,INTERVAL=13,INTERNAL_ID=14,ALP_EXCEPTION_FLOAT=15,
ALP_EXCEPTION_DOUBLE=16,UINT128=17,STRING=20,JSON=21,LIST=22,ARRAY=23,STRUCT=24,POINTER=25.

## Metadata section (`Checkpointer::serializeMetadata`, `src/storage/checkpointer.cpp:193`)
`StorageManager::serialize` (`src/storage/storage_manager.cpp:600-643`):
u64 num_node_tables; per { u64 tableID; NodeTable::serialize }   (sorted by tableID `:605-606`,
  partitioned parents erased `:610`; partition children serialize like ordinary node tables `:621-625`)
u64 num_rel_groups; per { u64 relGroupID; u64 numInnerRelTables;
  per { RelTableCatalogInfo{ u64 srcTableID; u64 dstTableID; u64 oid; u8 srcMultiplicity; u8 dstMultiplicity }
        + RelTable::serialize } }
(sorted by relGroupID `:607-608`)

`NodeTable::serialize` (`src/storage/table/node_table.cpp:1214-1220`): NodeGroupCollection
(`src/storage/table/node_group_collection.cpp:264-269`){ u64 numNodeGroups; per NodeGroup::serialize
(`src/include/storage/table/group_collection.h:43-49`); TableStats };
then u64 numIndexes; per Index (`src/storage/index/index.cpp:60-65`, `:76-88` for an unloaded index):
{ IndexInfo (`index.cpp:27-35`){ string name; string indexType; u64 tableID;
  u64 count + vector<u32> columnIDs; u64 count + vector<u8> keyDataTypes(PhysicalTypeID);
  bool isPrimary; bool isBuiltin }; u64 storageInfoSize + raw bytes }

TableStats (`src/storage/stats/table_stats.cpp:47-52`): u64 cardinality; u64 numColumnStats;
per ColumnStats (`src/include/storage/stats/column_stats.h:46-60`):
```
u8 hasHll;    if 1: u8[64] HyperLogLog registers   (hyperloglog.h:16-18 P=6, M=64; hyperloglog.cpp:76-78)
u8 hasMinMax; if 1: f64 min; f64 max                 (v0.22.1 only; read gate >= 48)
```
Changed at v0.22.1: the `hasMinMax` block is new. The reader consumes it only when the storage
version is `>= STORAGE_VERSION_48` (`column_stats.h:72-88`; constant at
`src/include/storage/storage_version_info.h:38`), and every v0.22.1 writer emits it (`:53-59`). Each
ColumnStats entry therefore grows by 1 byte, or by 17 bytes when min/max is set. `min` and `max`
are IEEE doubles in the column's physical domain (`std::optional<double>`, `column_stats.h:25-26`),
tracked by `ColumnStats::updateMinMax` (`src/storage/stats/column_stats.cpp:16-98`) for INT8, INT16,
INT32, INT64, UINT8, UINT16, UINT32, UINT64, FLOAT, DOUBLE, DATE (days), and TIMESTAMP,
TIMESTAMP_TZ, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_SEC (the raw `timestamp_t.value`); nulls are
skipped (`:21-23`). Every other type (SERIAL, INT128, UINT128, DECIMAL, BOOL, INTERVAL, strings,
nested types) leaves min/max unset (`:95-96`). INT64/UINT64 values above 2^53 are rounded by the
`static_cast<double>` (`:47`, `:67`). Native performs no `min <= max` check and accepts any nonzero
flag byte as true (`deserializeValue<bool>`). The same TableStats layout is used by node tables and
by every relationship direction (`NodeGroupCollection::serialize` at `node_group_collection.cpp:268`).
Fixtures: `catalog/bench-db` and `node-scan/scan-db` (ranged INT64/DATE columns),
`catalog/negatives/column-range-flag-2.metadata.bin` and
`catalog/negatives/column-range-inverted.metadata.bin` (corruptions of Person column 0).

`NodeGroup::serialize` (`src/storage/table/node_group.cpp:771-788`): u64 nodeGroupIdx;
bool enableCompression; u8 format (NodeGroupDataFormat REGULAR=0, CSR=1,
`src/include/storage/table/chunked_node_group.h:37`); bool hasCheckpointedData; if true the
checkpointed chunked group. CSR node groups use `CSRNodeGroup::serialize`
(`src/storage/table/csr_node_group.cpp:940-953`), same frame:
  if CSR: ChunkedCSRNodeGroup (`src/storage/table/csr_chunked_node_group.cpp:252-259`){ ColumnChunk
    csrOffsetHeader; ColumnChunk csrLengthHeader; then ChunkedNodeGroup body }
  ChunkedNodeGroup body (`src/storage/table/chunked_node_group.cpp:689-701`): u64 numChunks;
    per ColumnChunk::serialize; u64 startRowIdx; bool hasVersionInfo; if true VersionInfo::serialize

ColumnChunk::serialize (`src/storage/table/column_chunk.cpp:208-215`): bool enableCompression;
u64 numSegments; per ColumnChunkData::serialize
ColumnChunkData::serialize (`src/storage/table/column_chunk_data.cpp:669-683`): LogicalType;
ColumnChunkMetadata (`src/storage/table/column_chunk_metadata.cpp:115-120`){ u32 startPageIdx;
  u32 numPages; u64 numValues; CompressionMetadata }; bool enableCompression; bool hasNull; if true
  a NullChunkData (`column_chunk_data.cpp:859-863`: its ColumnChunkMetadata only);
  then by physical: STRING/JSON(20/21): { ColumnChunkData index; { ColumnChunkData dictOffset;
  ColumnChunkData dictData } } (`src/storage/table/string_chunk_data.cpp:292`,
  `src/storage/table/dictionary_chunk.cpp:149`);
  LIST/ARRAY(22/23): { ColumnChunkData size; ColumnChunkData data; ColumnChunkData offset }
  (`src/storage/table/list_chunk_data.cpp:431`);
  STRUCT(24): u64 count + per ColumnChunkData (`src/storage/table/struct_chunk_data.cpp:68`)

CompressionMetadata (`src/storage/compression/compression.cpp:202-215`): StorageValue min (16B
int128 union); StorageValue max (16B); u8 compression (`src/include/storage/compression/compression.h:115-121`:
UNCOMPRESSED=0, INTEGER_BITPACKING=1, BOOLEAN_BITPACKING=2, CONSTANT=3, ALP=4);
if ALP { u8 exp; u8 fac; u32 exceptionCount; u32 exceptionCapacity } (`compression.cpp:143-148`);
children: ALP -> 1 recursive child, else 0 (`:211-214`, `:232-234`).

VersionInfo (`src/storage/table/version_info.cpp:976-988`): u64 numVectors; per { bool hasVectorVersion; if true
  VectorVersionInfo (`:510-555`): u8 insertionStatus (NO_INSERTED=0, CHECK_VERSION=1,
  ALWAYS_INSERTED=2, `:17`); u8 deletionStatus (NO_DELETED=0, CHECK_VERSION=1, `:20`);
  if deletion CHECK_VERSION { u64 sameDeletionVersion; if sameDeletionVersion == u64max { u64[2048] deletedVersions } } }
Changed values at v0.22.1 (layout unchanged): an in-memory insertion status CHECK_VERSION is written
as ALWAYS_INSERTED (`:522-526`), so a v49 file never carries insertion status 1, and the reader
asserts NO_INSERTED or ALWAYS_INSERTED (`:562-563`). `sameDeletionVersion` and every
`deletedVersions[i]` pass through `collapseCommittedDelete` (`:496-507`, applied at `:540` and
`:545-547`): a committed timestamp (`< START_TRANSACTION_ID = 2^63`,
`src/include/transaction/transaction.h:89-90`) is written as 0, while INVALID_TRANSACTION (u64max)
and uncommitted values pass through. A deleted slot of a v49 file therefore always holds 0; a
live slot holds u64max. Details and fixtures: `node-columns-wire-facts.md`, section "Version info".

Page manager tail (`FreeSpaceManager::serializeInternal`, `src/storage/free_space_manager.cpp:147-159`):
u64 numEntries; per { u32 startPageIdx; u32 numPages }.

## Misc
INTERNAL_CATALOG_SET_START_OID = 2^63 (`src/include/catalog/catalog_set.h:98`; internal sets:
internalTables, internalSequences, internalFunctions).
Functions set serializes 0 entries (`catalog_set.cpp:274-281`); types set contains the built-in JSON
entry; graphs set mirrors node tables.
Property definitions map is std::map -> sorted by propertyID; columnIDs unordered -> hash order.
`RelTable::serialize` (`src/storage/table/rel_table.cpp:1184-1190`): u64 nextRelOffset; then one
NodeGroupCollection per materialized direction (`RelTableData::serialize`,
`src/storage/table/rel_table_data.cpp:293-295`); see `csr-relationships-wire-facts.md` for the
direction set.

## Fixture-verified (`catalog/bench-schema-only-db`, oracle Lbug 0.22.1)
- Catalog consumed 8657 bytes of a 3-page range; metadata consumed 12596 bytes of a 5-page range
  (manifest `expectedSchema.sectionFacts`); the page-manager tail had 0 entries.
- The bytes after the consumed end of the last catalog or metadata page are not guaranteed zero:
  `InMemFileWriter` allocates its page buffers uninitialized
  (`src/common/serializer/in_mem_file_writer.cpp:22`, `allocateBuffer(false, ...)`) and flushes
  whole pages (`:50`). The v49 `catalog/bench-db` catalog tail holds 66 non-zero bytes and the
  `catalog/bench-index-db` catalog tail 22 (manifest `trailingNonZeroBytes`); the other section
  tails recorded in `expectedSchema.sectionFacts` are zero. The writer code is unchanged from
  `v0.21.1`; only the stale heap content differs between releases. Readers stop at the consumed
  end and never interpret the tail.
- Value.childrenSize is uint32 (`value.h:303`), despite children being std::vector.
- Metadata node tables each carry per-table IndexInfo `_PK` type HASH, isPrimary=true, isBuiltin=true,
  storage-info buffer 8 bytes (built-in primary-key index), even though the catalog `indexes` set is empty.
- Catalog sets for the schema-only bench DB: tables=31 entries (8 node + 23 rel), sequences=0,
  functions=0, types=1 (JSON), indexes=0, macros=0, internal* nextOID=2^63 with 0 entries, graphs=8.
- nextOID of the functions set counts built-in registrations (280 at v0.22.1) even with 0
  serialized entries.

## Fixture-verified additions (decode level)
- NullChunkData::serialize writes ONLY its ColumnChunkMetadata (page range, numValues, compression
  metadata): no LogicalType frame, no enable-compression flag, no has-null flag
  (`column_chunk_data.cpp:859-863`).
- Node-group chunk vectors and TableStats cover the USER property columns only; the node-internal-ID
  column is not part of the chunked group (`catalog/bench-schema-only-db` `Comment`: 6 properties ->
  6 column stats).
- _PK IndexInfo: name "_PK", type "HASH", columnIds=[first user column], keyDataTypes=[the PK
  column's PHYSICAL type code], isPrimary=true, isBuiltin=true, storage buffer 8 bytes.
- Checkpointed REGULAR node group of a small table: data chunk with CONSTANT compression has
  startPageIdx=INVALID_PAGE_IDX and numPages=0; INTEGER_BITPACKING chunk occupies real pages.
- VersionInfo with no deletions serializes vectors_info_size=0 (empty vector list).

## Fixture-verified additions (from the generated fixture corpus)
- CREATE SEQUENCE / CREATE MACRO / CREATE HASH INDEX all work on the released v0.22.1 CLI; the
  corpus carries SEQUENCE_ENTRY, SCALAR_MACRO_ENTRY, and INDEX_ENTRY catalog entries
  (`catalog/bench-db`, `catalog/bench-index-db`). The binder uppercases macro names (entry
  ADD_ONE); explicit index entry names are "<tableID>_<name>"
  (`src/include/catalog/catalog_entry/index_catalog_entry.h:63,68`).
- Explicit CREATE INDEX does not change the metadata section's per-table IndexInfos: every node
  table keeps exactly one builtin _PK HASH IndexInfo (isPrimary, isBuiltin, 8-byte storage info).
- dataFileNumPages is u32 at offset 45 (`src/storage/database_header.cpp:84-85`); page-zero bytes
  49+ are stale uninitialized memory.
- Multi-session databases can keep stale pages beyond dataFileNumPages (`catalog/bench-db`:
  397-page file, 387-page header); the header count bounds the decodable range, recorded per db as
  trailingStalePages.
- functions-set nextOID is per-db (280 schema-only; 560 after further DDL sessions).
- Rel direction TableStats.cardinality serializes 0 even with stored relationships, and every
  relationship-direction ColumnStats carries `hasMinMax = 0` (manifest `fwdColumnStats` /
  `bwdColumnStats` ranges are null).
- LIST-partitioned node tables (`catalog/partition-list-db`): the parent and each child are
  separate node-table entries; the metadata section serializes the children and not the parent.
- CatalogSet stream order is hash order, not OID or creation order.
- Native oracle negative behavior (recorded per case in `catalog/catalog-manifest.json`): unknown/dummy tags
  crash with UNREACHABLE_CODE (`catalog_entry.cpp:63`); a truncated numEntries reads past EOF; a
  duplicate table name can fail at load or pass depending on checkpoint layout; a STRING property
  with an INT64 physical type opens fine (logical/physical validation is the reader's job); a
  corrupt inner-rel src table ID SEGFAULTS with no diagnostic; a StorageFormat code of 3, a
  column-range flag byte of 2, and an inverted column range all open (no range checks). The Java
  readers reject every one of these deterministically before publishing a snapshot.
