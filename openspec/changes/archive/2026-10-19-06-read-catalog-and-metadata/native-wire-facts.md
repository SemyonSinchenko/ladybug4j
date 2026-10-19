# Native wire facts for stage 06 (verified against git tag v0.21.1 of ladybug/)

All values little-endian, no alignment. Strings: u64 byte length + UTF-8 bytes.
Vectors/maps: u64 count + elements. bool: 1 byte, exactly 0 or 1.
C++ `enum class X : uint8_t` serializes as 1 byte. writeDebuggingInfo writes nothing in normal builds.

## Widths (common/types/types.h)
column_id_t=u32, property_id_t=u32, idx_t=u32, row_idx_t=u64, node_group_idx_t=u64,
length_t=u64, sequence_id_t=u64, oid_t=u64, table_id_t=u64, offset_t=u64, cardinality_t=u64.

## Catalog section (Checkpointer::serializeCatalog -> Catalog::serialize)
Ten consecutive CatalogSets in order: tables, sequences, functions, types, indexes, macros,
internalTables, internalSequences, internalFunctions, graphs.

CatalogSet: u64 nextOID; u64 numEntries; entries.
CatalogEntry: u8 type tag; string name; u64 oid; bool hasParent; kind payload.
Tags (catalog_entry_type.h): NODE_TABLE_ENTRY=0, REL_GROUP_ENTRY=2, FOREIGN_TABLE_ENTRY=4 (never serialized),
SCALAR_MACRO_ENTRY=10, AGGREGATE_FUNCTION_ENTRY=20, SCALAR_FUNCTION_ENTRY=21, REWRITE_FUNCTION_ENTRY=22,
TABLE_FUNCTION_ENTRY=23, COPY_FUNCTION_ENTRY=25, STANDALONE_TABLE_FUNCTION_ENTRY=26 (never serialized),
SEQUENCE_ENTRY=40, TYPE_ENTRY=41, INDEX_ENTRY=42, GRAPH_ENTRY=50, DUMMY_ENTRY=100 (UNREACHABLE).

### Table prefix (TableCatalogEntry::serialize) for tags 0 and 2
string comment; PropertyDefinitionCollection{
  u32 nextColumnID; u32 nextPropertyID;
  std::map<property_id_t, PropertyDefinition> definitions  (SORTED std::map): u64 count, per: u32 key + PropertyDefinition;
  unordered_map<property_id_t, column_id_t> columnIDs: u64 count, per: u32 + u32 }
PropertyDefinition: string name; LogicalType; ParsedExpression defaultExpr.

### Node table payload (NodeTableCatalogEntry, v47 = all gates open)
string primaryKeyName;
vector<SortedByProperty>: u64 count, per { string propertyName; bool ascending };
bool csr; u64 csrChangeEpoch;
string storage;
u8 storageFormat (StorageFormat: NONE=0, ICEBUG_DISK=1);
bool isPartitioned; if true {
  u8 method (BoundPartitionMethod: HASH=0, RANGE=1, LIST=2); string partitionColumnName;
  u32 partitionColumnID; u64 numPartitions; vector<u64> childTableIDs;
  u64 numListKeys; per { string encodedKey; u64 tableID } }
bool isPartitionChild; if true { u64 parentTableID; u64 partitionIndex }

### Rel group payload (RelGroupCatalogEntry)
u8 srcMultiplicity (RelMultiplicity MANY=0, ONE=1); u8 dstMultiplicity;
u8 storageDirection (ExtendDirection FWD=0, BWD=1, BOTH=2);
string storage; bool hasScanFunction (a presence flag only; the scan function's own payload is
  never serialized in v0.21.1 and the flag gates nothing - the vector, storageFormat, and CSR
  fields always follow, per RelGroupCatalogEntry::serialize);
vector<RelTableCatalogInfo>: u64 count, per { u64 srcTableID; u64 dstTableID; u64 oid;
  u8 srcMultiplicity; u8 dstMultiplicity };
u8 storageFormat; bool csrSortedByDest; u64 csrChangeEpoch

### Macro (SCALAR_MACRO_ENTRY): ScalarMacroFunction::serialize
ParsedExpression expression; vector<string> positionalArgs; u64 count defaultArgs, per { string key; ParsedExpression }

### Sequence (SEQUENCE_ENTRY)
u64 usageCount; i64 currVal; i64 increment; i64 startValue; i64 minValue; i64 maxValue; bool cycle

### Type (TYPE_ENTRY): LogicalType frame (below)
### Graph (GRAPH_ENTRY): bool isAnyGraph
### Index (INDEX_ENTRY)
string type; u64 tableID; string indexName; vector<u32> propertyIDs; u64 auxBufferSize + raw bytes

## ParsedExpression (parsed_expression.cpp)
u8 type (ExpressionType u8); string alias; string rawName; u64 childrenCount + recursive children;
THEN per-type payload (children vector comes BEFORE serializeInternal):
- LITERAL=70: Value frame
- VARIABLE=90: string variableName
- PROPERTY=60: string propertyName
- FUNCTION=110: bool isDistinct; string functionName; u64 count + vector<string> optionalArguments
- CASE_ELSE=200: optional caseExpr (bool isNull-style flag: writes `value==nullptr` bool first, value if !null);
  u64 alternativesCount; per { ParsedExpression when; ParsedExpression then }; optional elseExpr
- PARAMETER=100 / SUBQUERY=190: serializeInternal = UNREACHABLE (never serialized) -> reject
- any other type: UNREACHABLE in deserialize -> reject
Note serializeOptionalValue writes bool `value == nullptr` then value if non-null.

## Value (value.cpp)
LogicalType; bool isNull; u64 childrenSize; then by PHYSICAL type:
BOOL=1, INT64=8, INT32=4, INT16=2, INT8=1, UINT64=8, UINT32=4, UINT16=2, UINT8=1, INT128=16,
DOUBLE=8, FLOAT=4, INTERVAL=16 (i32 days, i32 months, i64 micros), INTERNAL_ID=16 (u64 offset, u64 table),
UINT128=16, STRING/JSON: string, LIST/ARRAY/STRUCT: childrenSize recursive Values,
ANY: no payload but isNull must be true (else UNREACHABLE).

## LogicalType (types.cpp)
u8 logicalID; u8 physicalID; u8 category (INTERNAL=0, UDT=1); extra:
- category UDT: string typeName
- physical LIST(22): child LogicalType
- physical ARRAY(23): child LogicalType + u64 numElements
- physical STRUCT(24): u64 count + per { string name; LogicalType }
- else logical DECIMAL(41): u32 precision; u32 scale
- else nothing
LogicalTypeID: ANY=0,NODE=10,REL=11,RECURSIVE_REL=12,SERIAL=13,BOOL=22,INT64=23,INT32=24,INT16=25,INT8=26,
UINT64=27,UINT32=28,UINT16=29,UINT8=30,INT128=31,DOUBLE=32,FLOAT=33,DATE=34,TIMESTAMP=35,TIMESTAMP_SEC=36,
TIMESTAMP_MS=37,TIMESTAMP_NS=38,TIMESTAMP_TZ=39,INTERVAL=40,DECIMAL=41,INTERNAL_ID=42,UINT128=43,
STRING=50,BLOB=51,LIST=52,ARRAY=53,STRUCT=54,MAP=55,UNION=56,POINTER=58,UUID=59,JSON=60.
PhysicalTypeID: ANY=0,BOOL=1,INT64=2,INT32=3,INT16=4,INT8=5,UINT64=6,UINT32=7,UINT16=8,UINT8=9,INT128=10,
DOUBLE=11,FLOAT=12,INTERVAL=13,INTERNAL_ID=14,ALP_EXCEPTION_FLOAT=15,ALP_EXCEPTION_DOUBLE=16,UINT128=17,
STRING=20,JSON=21,LIST=22,ARRAY=23,STRUCT=24,POINTER=25.

## Metadata section (Checkpointer::serializeMetadata)
StorageManager::serialize:
u64 num_node_tables; per { u64 tableID; NodeTable::serialize }   (sorted by tableID, partitioned parents erased)
u64 num_rel_groups; per { u64 relGroupID; u64 numInnerRelTables;
  per { RelTableCatalogInfo{ u64 srcTableID; u64 dstTableID; u64 oid; u8 srcMultiplicity; u8 dstMultiplicity }
        + u64 nextRelOffset + RelTable::serialize(two per-direction NodeGroupCollections, FWD then BWD) } }
(sorted by relGroupID)

NodeTable::serialize: NodeGroupCollection{ u64 numNodeGroups; per NodeGroup::serialize;
  TableStats{ u64 cardinality; u64 numColumnStats; per ColumnStats{ bool hasHll; if true u8[64] } } }
then u64 numIndexes; per { IndexInfo{ string name; string indexType; u64 tableID;
  u64 count + vector<u32> columnIDs; u64 count + vector<u8> keyDataTypes(PhysicalTypeID);
  bool isPrimary; bool isBuiltin }; u64 storageInfoSize + raw bytes }

NodeGroup::serialize: u64 nodeGroupIdx; bool enableCompression; u8 format(REGULAR=0, CSR=1);
bool hasCheckpointedData; if true {
  if CSR: ChunkedCSRNodeGroup{ ColumnChunk csrOffsetHeader; ColumnChunk csrLengthHeader; then ChunkedNodeGroup body }
  ChunkedNodeGroup body: u64 numChunks; per ColumnChunk::serialize; u64 startRowIdx;
    bool hasVersionInfo; if true VersionInfo::serialize }

ColumnChunk::serialize: bool enableCompression; u64 numSegments; per ColumnChunkData::serialize
ColumnChunkData::serialize: LogicalType; ColumnChunkMetadata{ u32 startPageIdx; u32 numPages; u64 numValues;
  CompressionMetadata }; bool enableCompression; bool hasNull; if true another ColumnChunkData (null chunk);
  then by physical: STRING/JSON(20/21): { ColumnChunkData index; { ColumnChunkData dictOffset; ColumnChunkData dictData } };
  LIST/ARRAY(22/23): { ColumnChunkData size; ColumnChunkData data; ColumnChunkData offset };
  STRUCT(24): u64 count + per ColumnChunkData

CompressionMetadata: StorageValue min (16B int128 union); StorageValue max (16B); u8 compression
(UNCOMPRESSED=0, INTEGER_BITPACKING=1, BOOLEAN_BITPACKING=2, CONSTANT=3, ALP=4);
if ALP { u8 exp; u8 fac; u32 exceptionCount; u32 exceptionCapacity };
children: ALP -> 1 recursive child, else 0.

VersionInfo: u64 numVectors; per { bool hasVectorVersion; if true:
  u8 insertionStatus(NO_INSERTED=0,CHECK_VERSION=1,ALWAYS_INSERTED=2); u8 deletionStatus(NO_DELETED=0,CHECK_VERSION=1);
  if CHECK_VERSION { u64 sameDeletionVersion; if sameDeletionVersion == u64max { u64[2048] deletedVersions } } }

Page manager tail (FreeSpaceManager): u64 numEntries; per { u32 startPageIdx; u32 numPages }.

## Misc
INTERNAL_CATALOG_SET_START_OID = 2^63 (internal sets: internalTables, internalSequences, internalFunctions).
Functions set serializes 0 entries; types set contains built-in JSON entry; graphs set mirrors node tables.
Property definitions map is std::map -> sorted by propertyID; columnIDs unordered -> hash order.
RelTable::serialize: u64 nextRelOffset; then TWO per-direction NodeGroupCollections (FWD then BWD).

## Fixture-verified (scratch bench-schema DB, schema-only, oracle Lbug 0.21.1)
- Catalog consumed 8657 of 3 pages; remainder of the last page is ZERO padding (InMemFileWriter flush).
  Same for metadata: 12453 of 5 pages used, zero padding; page-manager tail had 0 entries.
- Value.childrenSize is uint32 (value.h), despite children being std::vector.
- Metadata node tables each carry per-table IndexInfo `_PK` type HASH, isPrimary=true, isBuiltin=true,
  storage-info buffer 8 bytes (built-in primary-key index), even though the catalog `indexes` set is empty.
- Catalog sets for the schema-only bench DB: tables=31 (8 node + 23 rel), sequences=0, functions=0,
  types=1 (JSON), indexes=0, macros=0, internal* nextOID=2^63 with 0 entries, graphs=8.
- nextOID of functions set counts built-in registrations (277) even with 0 serialized entries.

## Fixture-verified additions (round 2, decode-level)
- NullChunkData::serialize writes ONLY its ColumnChunkMetadata (page range, numValues, compression
  metadata): no LogicalType frame, no enable-compression flag, no has-null flag (column_chunk_data.cpp).
- Node-group chunk vectors and TableStats cover the USER property columns only; the node-internal-ID
  column is not part of the chunked group (fixture-db Person: 2 props -> 2 chunks, 2 column stats).
- _PK IndexInfo: name "_PK", type "HASH", columnIds=[first user column], keyDataTypes=[the PK
  column's PHYSICAL type code], isPrimary=true, isBuiltin=true, storage buffer 8 bytes.
- Checkpointed REGULAR node group of a small table: data chunk with CONSTANT compression has
  startPageIdx=INVALID_PAGE_IDX and numPages=0; INTEGER_BITPACKING chunk occupies real pages.
- VersionInfo with no deletions serializes vectors_info_size=0 (empty vector list).

## Fixture-verified additions (round 3, from the generated fixture corpus)
- CREATE SEQUENCE / CREATE MACRO / CREATE HASH INDEX all work on the released v0.21.1 CLI; the
  corpus now carries SEQUENCE_ENTRY, SCALAR_MACRO_ENTRY, and INDEX_ENTRY catalog entries. The
  binder uppercases macro names (entry ADD_ONE); explicit index entry names are "<tableID>_<name>".
- Explicit CREATE INDEX does not change the metadata section's per-table IndexInfos: every node
  table keeps exactly one builtin _PK HASH IndexInfo (isPrimary, isBuiltin, 8-byte storage info).
- dataFileNumPages is u32 at offset 45; page-zero bytes 49+ are stale uninitialized memory.
- Multi-session databases can keep stale pages beyond dataFileNumPages (bench-db: 396-page file,
  386-page header); the header count bounds the decodable range, recorded per db as
  trailingStalePages.
- functions-set nextOID is per-db (277 schema-only; 554 after further DDL sessions).
- Rel direction TableStats.cardinality serializes 0 even with stored relationships.
- CatalogSet stream order is hash order, not OID or creation order.
- Native oracle negative behavior (recorded per case in catalog-manifest.json): unknown/dummy tags
  crash with UNREACHABLE_CODE; a truncated numEntries reads past EOF; a duplicate table name can
  fail at load or pass depending on checkpoint layout; a STRING property with an INT64 physical
  type opens fine (logical/physical validation is the reader's job); a corrupt inner-rel src
  table ID SEGFAULTS with no diagnostic. The Java readers reject every one of these
  deterministically before publishing a snapshot.
