# Source-level audit, Ladybug v0.21.1 (storage 47) -> v0.22.1 (storage 49)

Status: source-read audit made during the retarget to v0.22.1 (2026-10-31), by diffing the two tag
tarballs and reading every serialize/deserialize body. It is NOT fixture-verified except where
`version-47-to-49-diff.md` (the checked table) names a fixture. It is kept as the starting point for
reading more than one storage version (format profiles): it lists every version-gated field, WAL frame
delta and semantic (binder/planner/function) difference between the two tags. Re-verify any line
against the `ladybug/` checkout at the tags before relying on it. Line numbers are v0.22.1 unless marked.
Paths under `/tmp/lbsrc/` refer to the tag tarballs used at the time.

Native readers at v0.22.1 accept storage versions 40-49 (`canOpenStorageVersion`) through
version-gated deserialization (`forceCheckpointOnClose`, `src/main/database.cpp:204`). Released storage
versions by tag: 0.11.x -> 39; 0.12-0.16.1 -> 40 (retroactive); 0.17.x -> 41; 0.18.x -> 42;
0.19.x -> 43; 0.20.0-0.21.2 -> 47; 0.22.0-0.22.1 -> 49. Versions 44-46 and 48 were never released.
Upstream main had moved to storage version 53 by 2026-12.

Trap recorded during the audit: reading v48/v49 metadata without passing the version to the catalog
and metadata readers misparses silently (the extra `has_min_max` byte is read as the next column's
`hasHll`).

---

## Part 1: on-disk format

### 0. Version gates

- src/include/storage/storage_version_info.h:36-43: new STORAGE_VERSION_48 (column min/max in
  table stats) and STORAGE_VERSION_49 (partition-child listPartitionKey). :57-59 maps 0.21.2 -> 47,
  0.22.0 -> 49, and 0.22.1 -> 49. 48 has no release of its own.
- :64-68 canOpenStorageVersion accepts 40..46, 47, 48, and 49 (current). v0.22.1 opens v47 files
  and rewrites them as 49 on its next checkpoint (checkpointer.cpp:238 and :298 stamp
  getStorageVersion()).
- Database header layout is unchanged: database_header.cpp and database_header.h are byte-identical.
  Magic "LBUG", u64 storageVersion = 49, two PageRanges, int128 databaseID, u8 header format version
  2, and u32 dataFileNumPages, 49 bytes in total.
- Java: storage/.../DatabaseHeader.java:44-52 rejects any version other than
  NativeFormat.STORAGE_VERSION (47, common/.../contract/NativeFormat.java:28). The spec matches:
  openspec/specs/format/native-v47/spec.md:10-19 (MUST reject 48 and unknown versions).
  A v49 file therefore fails closed at page zero. No silent misparse is possible today.
- Every gated read below sits behind this header check. Any future v48/v49 support must thread the
  header's storage version into CatalogReader and StorageMetadataReader. Without it the
  column-stats change (item 2) misparses silently, because the extra bool would be read as the
  next column's hasHll.

### 1. Catalog: node-table partition child (v49)

- node_table_catalog_entry.cpp:105-114 (serialize). After `u64 parentTableID; u64 partitionIndex`
  it now writes `std::string listPartitionKey` (u64 length + bytes). The key is empty for HASH
  children and for the initial unkeyed LIST partition, so it is 8 zero bytes in those cases.
  Read gate: :196-200 `>= STORAGE_VERSION_49`.
- Before: `bool isPartitionChild; if true { u64 parentTableID; u64 partitionIndex }`.
  After: `... if true { u64 parentTableID; u64 partitionIndex; u64 keyLen; u8[keyLen] key }`.
- Java: storage/.../CatalogReader.java:452-456 (readNodeTablePayload). CatalogEntry.PartitionChild
  record (catalog/.../CatalogEntry.java:125) has no key field.
- Provenance: fixtures/native-v47/provenance/catalog-and-metadata-wire-facts.md:39.
  Spec: openspec/specs/catalog/native-metadata-read/spec.md:60-61 ("version-47 table-level fields
  including partitioning and partition-child references").
- Emitted: only for databases with partitioned node tables (CREATE NODE TABLE ... PARTITION BY).
  Every partition child then carries it, even when the key is empty. The current corpus has no
  partitioned tables. (The node-scan manifest's "copy-partitioned" means COPY partitioning, not
  catalog partitions.)
- Also in the WAL: CREATE_CATALOG_ENTRY_RECORD serializes the entry eagerly, so WAL catalog bodies
  of partition children carry the key. Java keeps those bodies opaque.
- Writer behavior change: catalog.cpp now calls setPartitionInfo on the parent before the WAL
  create record is logged (about :690-700). The bytes are not affected.

### 2. Table statistics: column min/max (v48)

- src/include/storage/stats/column_stats.h:46-60 serialize, :62-90 deserialize. After
  `bool hasHll; if true HLL(u8[64])` it now writes `bool hasMinMax; if true { double min; double max }`.
  Read gate: :75 `>= STORAGE_VERSION_48`. Writers always emit it.
- Before, per column: `u8 hasHll [u8[64]]`. After, per column: `u8 hasHll [u8[64]] u8 hasMinMax [f64 min, f64 max]`.
  The size of each ColumnStats entry grows by 1 byte, or by 17 bytes when min/max is present.
- Values are doubles in the physical domain (column_stats.cpp:16-97, updateMinMax):
  INT8..INT64, UINT8..UINT64, FLOAT, DOUBLE, DATE (days), and TIMESTAMP, TIMESTAMP_TZ, _MS, _NS,
  _SEC (raw int64 of timestamp_t). Nulls are skipped. All other types leave min/max unset:
  INT128, UINT128, DECIMAL, SERIAL, BOOL, INTERVAL, strings, nested types. Note that SERIAL is not
  in the switch. INT64/UINT64 values above 2^53 are rounded.
- Applies to both node tables and relationship directions. TableStats is serialized inside
  NodeGroupCollection::serialize (node_group_collection.cpp:268). table_stats.cpp is byte-identical.
- Java: storage/.../StorageMetadataReader.java:397-411 readTableStats (used at :115 for node
  tables and :489 for rel directions). HyperLogLog.java and the planner statistics are unaffected,
  and the HLL layout is unchanged (hyperloglog.h/.cpp byte-identical).
- Provenance: catalog-and-metadata-wire-facts.md:107. Spec:
  openspec/specs/storage/planner-statistics/spec.md:9-10.
- Emitted: YES, for every v49 database with at least one table. Every ColumnStats gains at least
  the hasMinMax byte. Nonzero min/max appears for every numeric, DATE, or TIMESTAMP column with a
  non-null value, which covers most fixtures (scan-db, the benchmark db, and others).
- The upstream optimizer consumes these values: cardinality_estimator range selectivity for <, <=,
  >, >= against a folded literal, unwrapping CAST.

### 3. StorageFormat enum

- src/include/common/enums/storage_format.h:9 `enum class StorageFormat : uint8_t { NONE, ICEBUG_DISK, LANCE }`.
  LANCE = 2 is new. It is set when the storage string ends with ".lance"
  (node_table_catalog_entry.cpp:34-35, rel_group_catalog_entry.cpp:26-27). This upgrade path runs
  only for pre-v41 files; otherwise the format comes from the binder or an extension.
- The persisted u8 field is unchanged. Only the value domain grew.
- Java: RelGroup.java:67, RelDirection.java:61, and StorageMetadataReader.java:445 reject code
  != 0 for rel groups. Inspector.java:895-900 prints "FORMAT<2>". There is no explicit node-table
  check. Node tables with a non-native format have external storage, so how they show up in the
  metadata section needs a check if they are ever supported.
- Provenance: catalog-and-metadata-wire-facts.md:34 (lists NONE=0 and ICEBUG_DISK=1).
- Emitted: only for lance-backed tables, which need an extension. Not in our fixtures.

### 4. Version info (MVCC) serialization

- src/storage/table/version_info.cpp:496-507 collapseCommittedDelete, :510-555
  VectorVersionInfo::serialize.
  - Insertion status: CHECK_VERSION(1) is now written as ALWAYS_INSERTED(2) (:522-526). In 0.21.1
    this was only a DASSERT, so a release build could in principle have written 1.
  - Deletion: sameDeletionVersion and every deletedVersions[i] pass through
    collapseCommittedDelete. A committed timestamp (< START_TRANSACTION_ID = 2^63) becomes 0.
    INVALID_TRANSACTION (u64max) and uncommitted values pass through unchanged.
- The layout is byte-identical: the same u8 statuses, the u64 sameDeletionVersion, and the
  conditional u64[2048] array. Only the values change: deleted slots now hold 0 instead of the
  deleting commit timestamp.
- Java: storage/.../CommittedVisibility.java:61-115 treats a row as deleted iff its version
  != INVALID_ID and rejects insertion CHECK_VERSION. Both remain correct for v49: v0.22.1 never
  writes insertion status 1, and 0 counts as deleted.
- Provenance: node-columns-wire-facts.md:76-85. The fixture fact "stamps every deleted slot with
  its commit timestamp, 0 for the checkpoint transaction" becomes "always 0" under v49.
  catalog-and-metadata-wire-facts.md:131-132 is unchanged.
- Emitted: YES, for any fixture with checkpointed deletes (scan-deletes-db). The bytes differ but
  the Java semantics agree.

### 5. Group collection serialization

- src/include/storage/table/group_collection.h:25-33 and :43-49 replace serializeVectorOfPtrs with
  an explicit loop. serializeVectorOfPtrs in 0.21.1 (serializer.h:99-105) is exactly
  `u64 count; per value->serialize`. The bytes are identical.

### 6. ART index storage info

- src/storage/index/art_index.cpp:288-303 serialize and :305-372 deserialize. When the tree has
  no page range and the index still holds 0.17-era entries, it writes the legacy entry list
  `u64 n; n * (u64 keySize, u8[keySize] key, u64 offset)` instead of the 16-byte tree info. The
  reader dispatches on the storage-info buffer size: exactly 16 bytes is a tree, anything else is
  an entry list. There is no version gate (comment at :307-311: "the storage version does not
  tell the two apart").
- The tree grammar is unchanged: art_index_disk.cpp, art_index.h, and art_index_disk_utils.h are
  byte-identical.
- Java: IndexStorageInfo.java (Art, 16 bytes), NativeFormat.IndexType.ART storageInfoBytes = 16.
  Provenance: index-wire-facts.md:170 and contract-format-and-limits-native-facts.md:69. Spec:
  openspec/specs/storage/indexes/spec.md:179-180 already says "Legacy entry-list storage info ...
  MUST be rejected as unsupported". That agrees with this change.
- Emitted: no. It only appears in databases originally created by 0.17 whose ART tree was never
  rewritten. 0.21.1 could not read such files at all (it always read 16 bytes).

### 7. Primary hash index

- On-disk layout is unchanged: hash_index_header.h, hash_index_slot.h, in_mem_hash_index.cpp,
  PrimaryKeyIndexStorageInfo (de)serialize, and the HashIndexUtils::hash, fingerprint, and slot-id
  functions are byte-identical.
- hash_index.cpp:540-544 and :579-584 change bypassShadowing from true to false for the slot
  DiskArrayCollection. This is writer-only: slot pages now go through the shadow file. The final
  checkpointed layout is the same. A crash mid-checkpoint no longer leaves unshadowed slot pages.
- Stale pre-0.21 string-key detection (the item the preliminary list left open):
  - hash_index_utils.h:64-84 hashStringPre021 reproduces the pre-0.21 sign-extending tail hash for
    signed-char platforms (x86-64).
  - :100-114 getHashIndexPositionForHash and getLegacyHashIndexPosition give the legacy sub-index.
  - hash_index.h:191-212 (HashIndex::lookupInternal): when the probe with the current hash misses
    and the legacy hash differs, it probes the legacy slot chain. A byte-equal hit throws
    RuntimeException "Detected a stale string primary-key hash index entry (issue #1092) ...".
  - hash_index.h:411-432 (PrimaryKeyIndex::lookup): when the current sub-index misses and the
    legacy sub-index differs, it looks up in the legacy sub-index. That lookup either finds the key
    or throws through the path above.
  - :457-471 insert and :490-505 appendNoLock refuse keys that already exist in their legacy
    sub-index. Writers still place keys by the current hash only.
- Java: HashIndex.java and HashIndexLoader.java probe the current hash only. Spec: indexes/spec.md:141
  and :160 (native hash layout and probe semantics). Provenance: index-wire-facts.md:110 (hash).
- Emitted: no layout change. Behavior differs only for files first written by <= 0.20.x on x86-64
  with non-ASCII STRING keys and later restamped. There v0.22.1 throws or finds the key where
  Ladybug4j (and v0.21.1) report it missing. No fixture has this shape.

### 8. Disk arrays, PIPs, overflow

- disk_array.cpp:55-68 adds PIP cycle detection, and :80-99 validateArrayPageIdxs checks that
  numAPs <= pips * 1023 and that every AP page is < numPages, at load. get() and update() now
  bounds-check the element index in release builds. disk_array_collection: staged header-page count
  (writer rollback). overflow_file.cpp:243-250 bounds-checks overflow page indexes. All of this is
  validation or writer-side. The layouts are byte-identical: the disk_array.h header struct, PIP
  (u32 next + 1023 u32), and DiskArrayCollection header pages.
- Java: HashIndexLayout/IndexPageReader and the overflow string decode. Ladybug4j already checks
  these bounds per its hostile-input rule. Worth confirming that PIP cycle detection exists on the
  Java side. Provenance: index-wire-facts.md:83-89.

### 9. Compression flush padding

- compression_flush_buffer.cpp:22-34: an uncompressed or compressed flush now zero-fills the rest
  of the allocated page range (non-in-memory files only). :152-158 zero-pads ALP data pages up to
  entry.numPages - numExceptionPages.
- Layout, metadata, and every CompressionType code are unchanged. compression.h and compression.cpp,
  float_compression, bitpacking*, and column_chunk_metadata are all byte-identical. Codes stay
  UNCOMPRESSED 0, INTEGER_BITPACKING 1, BOOLEAN_BITPACKING 2, CONSTANT 3, ALP 4
  (NativeFormat.CompressionType).
- Only trailing bytes past the encoded data within a chunk's page range change: zero instead of
  stale. Ladybug4j never interprets them. File hashes of regenerated fixtures would differ.

### 10. Column statistics in compression metadata (writer fix)

- column.cpp:347-363 Column::updateStatistics: `else if` became `if`, so an in-place update whose
  values extend both max and min now updates compMeta.min too.
- Impact: v0.21.1 files that saw such in-place updates can carry a too-high compMeta.min. Ladybug4j
  zone maps (ColumnPredicateSet.java:42-63) then inherit the native v0.21.1 behavior. No layout
  change. Emitted only after updates. Clean COPY-built fixtures are unaffected.

### 11. WAL

- Header: byte-identical (wal.cpp:394-401, FileDBIDUtils::writeDatabaseID + bool enableChecksums;
  file_db_id_utils.* identical). Java: WalHeader.java (17 bytes plus optional 8-byte checksum).
  The WAL header carries no storage version, so a v49 WAL cannot be told apart by its header.
- Framing and checksums: unchanged mechanism (u64 recordLength + payload, ChecksumWriter per
  object; checksum_reader/writer.* and checksum.cpp identical).
- Owner-catalog trailer, applied to every record: wal_record.cpp:21-31 appends
  `u64 len; u8[len] ownerCatalogName` after every record body, inside the length-delimited payload,
  so the checksum covers it. The name is "" for the main catalog (8 zero bytes) and the graph name
  for graph catalogs (setCatalogName in database_manager.cpp:213 and :400). On read (:100-134) the
  trailer is optional when the frame ends; overflow, NUL bytes, or trailing bytes are errors.
  BEGIN, COMMIT, and CHECKPOINT get it as well.
- New type: wal_record_base.h:35 UPDATE_SEQUENCE_NAMED_RECORD = 19, with payload
  update_sequence_named_record.cpp:14-19 `u64 sequenceID; u64 kCount; string sequenceName`.
  local_wal.cpp:102-106 now always emits 19. UPDATE_SEQUENCE_RECORD = 18 is still decodable but
  is no longer written.
- ALTER_TABLE_ENTRY_RECORD: alter_table_entry_record.cpp:138 appends `u64 addedRelTableOID` after
  the alter extra info. It is always written: INVALID_TABLE_ID (u64max) unless the alter type is
  ADD_FROM_TO_CONNECTION. Read at :147-149 only if remaining >= 16 bytes (OID plus at least the
  empty trailer).
- CHECKPOINT_RECORD: checkpoint_record.cpp:14-18 writes `u64 bundleFormatVersion`, which equals
  WAL::CHECKPOINT_BUNDLE_FORMAT_VERSION = 2 (wal.h:20). It is optional on read and defaults to 0.
  The v0.21.1 payload was the type byte only (length 1). The v0.22.1 payload is
  type + u64 2 + u64 0 (length 17).
- Checkpoint position: in v0.22.1, a checkpoint taken while a reader pins the WAL
  (checkpointer.cpp:425-444, pinWALRetirement) skips rotation. Its CHECKPOINT record then stays in
  the active WAL and later records follow it (mid-file CHECKPOINT; see the comment at wal.cpp:75-78
  and wal_replayer.cpp:735-760).
- WAL retirement: WAL::clear() (truncate) is replaced by retireActiveWAL() and retireFrozenWAL()
  (wal.cpp:213-259): truncate to 0, sync, delete, fsync the directory.
- Java: storage/.../wal/WalRecordType.java:16-28 (no code 19), WalFrame.java:177-191 (unknown
  type -> UNKNOWN_RECORD_TYPE stop), WalPayloadDecoder.java:61-131 (non-opaque records with
  remaining != 0 are rejected with "trailing payload byte(s) outside the v0.21.1 grammar").
  CreateCatalogEntry, CreateIndex, and AlterTableEntry are opaque whole-body (:134-138), so their
  trailer and OID bytes would be swallowed silently into the opaque body.
- Spec: openspec/specs/storage/wal-read/spec.md:9-10 ("MUST NOT apply record trailers, checkpoint
  payloads, or other rules from later Ladybug revisions"), :20-21 (trailing bytes diagnosed),
  :73-90 (checkpoint marker only final). A v0.22.1 WAL fed to `wal inspect` fails
  deterministically at the first BEGIN record (8 trailing bytes). That is consistent with the spec.
- Emitted: YES, for every v0.22.1 WAL fixture. Every frame differs. If the stage-W0 WAL fixtures
  are regenerated with v0.22.1, none of them decode under the current grammar.

### 12. Shadow file and checkpoint bundle

- ShadowFileHeader (src/include/storage/shadow_file.h:25-34) adds `uuid ownerDatabaseID`. The
  struct is memcpy'd into page 0 of `<db>.shadow`. int128_t is {u64 low; i64 high} with 8-byte
  alignment, so sizeof grows from 24 to 40 bytes: [0,16) databaseID, [16,20) u32 numShadowPages,
  [20,24) padding (indeterminate), [24,40) ownerDatabaseID, then zeros.
- flushAll (shadow_file.cpp:385-405) now writes databaseID = CHECKPOINT_BUNDLE_DATABASE_ID =
  int128{low=UINT64_MAX, high=INT64_MAX} (shadow_file.h:42-43), that is bytes ff*15 7f, plus the
  real owner ID at offset 24. Replay (:248-382) validates sizes and counts strictly, accepts the
  legacy ID through legacyDatabaseID, and reads the last shadowed DB-header page to check
  databaseID and dataFileNumPages.
- ShadowPageRecord serialize is unchanged (u32 fileIdx, u32 pageIdx; records vector at
  (numShadowPages+1)*4096).
- Java: Ladybug4j never parses the shadow file. WalReplayer.java:32-39 holds placeholders and
  PendingWalArtifacts.java checks existence only. No impact today.

### 13. Database directory files

- Unchanged suffixes (constants.h:69-72): `<db>.wal`, `<db>.wal.checkpoint`, `<db>.shadow`, `.tmp`,
  `<db>.checkpoint.intent.lock`, `<db>.checkpoint.apply.lock` (the lock helpers exist in 0.21.1 too).
  Graph files `<stem>.<graph><ext>` are unchanged.
- NEW: `<db>.pinned.tmp` (storage_utils.h:80-88). It is a 1-byte marker (0x01) written by
  checkpoint cleanup when WAL retirement was pinned (checkpointer.cpp:463-484) and removed by the
  next unpinned checkpoint or by recovery (wal_replayer.cpp:873). It only matters together with an
  active WAL that contains CHECKPOINT records, so the existing active-WAL guard already refuses
  that state. A stale marker without a WAL is harmless to native.
- Java: PendingWalArtifacts.java:33-40 (wal, wal.checkpoint, shadow). Spec wal-read/spec.md:107-117.
  Optionally list pinned.tmp as an artifact class later.
- Active WAL after a clean close: deleted in both versions (0.22.1 truncates, then deletes).

### 14. Byte-identical areas (checked)

- Build geometry, CMakeLists.txt:169-185: page size log2 12 (4096), vector capacity log2 11
  (2048), node group size log2 17 (131072). Only the version bump, OpenSSL pinning, /bigobj, and
  the extension version string 0.22.0 changed.
- Database header (database_header.cpp/.h), HEADER_FORMAT_VERSION 2, file_db_id_utils.
- Catalog framing: Catalog::serialize (byte-identical body), CatalogSet serialize and
  serializeSnapshot (deserialize only gains a back-pointer that is never serialized),
  CatalogEntry base, CatalogEntryType enum (catalog_entry_type.h identical), rel group entry
  serialize/deserialize (only the LANCE upgrade path changed), table catalog entry,
  PropertyDefinitionCollection and PropertyDefinition serialize (only locking added; the toCypher
  DEFAULT text change is not persisted), index catalog entry (index_catalog_entry.cpp identical;
  .h only adds setTableID), sequence, type, macro, function, graph entries, ParsedExpression
  (src/parser/expression identical), and LogicalType plus ExtraTypeInfo frames (types.cpp has no
  serialize change).
- Persisted enums: LogicalTypeID, PhysicalTypeID (types.h only LBUG_API), TableType,
  RelMultiplicity, ExtendDirection, RelDataDirection, BoundPartitionMethod (HASH 0, RANGE 1,
  LIST 2), CompressionType, NodeGroupDataFormat (REGULAR 0, CSR 1), InsertionStatus and
  DeletionStatus codes, IndexConstraintType, IndexDefinitionType, AlterType. The *.cpp enum diffs
  are toString default-removal only.
- Storage metadata: StorageManager, NodeTable, RelTable, RelTableData, NodeGroupCollection,
  NodeGroup, ChunkedNodeGroup, ChunkedCSRNodeGroup (including the CSR header) and CSRNodeGroup,
  ColumnChunk, ColumnChunkData, NullChunkData, StructChunkData, and ColumnChunkMetadata plus
  CompressionMetadata serialize/deserialize bodies. Free space manager, page manager, PageRange.
  HyperLogLog. Serializer, Deserializer (only getRemainingReadLimit added), BufferReader/Writer,
  BufferedFile, checksum.
- ValueVector::serialize (WAL value vectors) is identical. deSerialize now rejects
  num_values > 2048, which Ladybug4j already bounds (WalPayloadDecoder MAX_DECODED_VALUES).
- CSR: the InMemChunkedCSRHeader additions (indexBase, headerLimit, decodedRanges) are scan-only
  and never serialized. "Nodes past the on-disk header size have no lists" matches
  csr-relationships-wire-facts.md:48.

### 15. Read-path semantic deltas found while auditing (not format; hand to the semantic audit)

- Struct nulls: ValueVector::setNull and setAllNull on a STRUCT (not UNION) now null every field
  (value_vector.cpp, about :500-540). StructColumn::scanSegment (struct_column.cpp:69) and
  StructChunkData::scan (struct_chunk_data.cpp:156) apply setNullFieldsOfNullStructs, because
  "Files may hold non-null field values under a null struct". Lookup of a null struct returns
  before decoding fields. Column::lookupSegment handles constant-compressed null chunks
  (column.cpp:301-322). Ladybug4j should verify that field access under a null struct yields null
  for v47 files that hold non-null child values. v0.22.1 writers also set child-null bits for null
  structs, so v49 bytes differ in content but not in layout.
- Zone-map pushdown through CAST is restricted to stats-preserving casts
  (column_predicate.cpp:63-101 castKeepsStats). ColumnConstantPredicate::filter is new.
  Compare with Ladybug4j ColumnPredicateSet.
- DECIMAL toString of negative values with leading zeros is fixed (types.cpp:62-80): v0.21.1
  printed "0.-5" style output, v0.22.1 prints "-0.05". This is output-formatting parity.
- Macro names: containsMacro uppercases its argument, and getScalarMacroCatalogEntry looks in the
  macros set.

### 16. Summary of what a v0.22.1 writer emits for fixture-shaped databases

| Item | Clean checkpointed DB | WAL fixtures |
|---|---|---|
| Header storage version 49 | yes, always | n/a |
| ColumnStats hasMinMax (+ 2 doubles) | yes, every table | catalog/metadata not in WAL |
| Partition-child listPartitionKey | only with partitioned tables (none today) | in CREATE_CATALOG_ENTRY bodies |
| Version-info delete stamps -> 0 | yes, if deletes are checkpointed | n/a |
| LANCE storage format | no (extension) | no |
| ART entry-list storage info | no (0.17-origin only) | no |
| Hash legacy probing | behavior only, restamped <= 0.20 files | n/a |
| Flush zero padding | yes (unread trailing bytes) | n/a |
| WAL owner trailer on every record | n/a | yes, every frame |
| UPDATE_SEQUENCE_NAMED_RECORD (19) | n/a | yes, replaces 18 |
| ALTER addedRelTableOID | n/a | yes, every ALTER |
| CHECKPOINT bundleFormatVersion=2 | n/a | yes |
| Mid-file CHECKPOINT and `.pinned.tmp` | only with a reader open during checkpoint | possible |
| Shadow header 40 B with bundle sentinel | only mid-checkpoint crash | n/a |

---

## Part 2: semantic differences (binder, planner, functions)

Legend for impact: R = observable query results; P = plan shape / EXPLAIN / optimizer-trace goldens;
C = cardinality/cost numbers; E = error text; N = no observable change in current scope.

---------------------------------------------------------------------------------------------------
### A. In scope (affects implemented features)
---------------------------------------------------------------------------------------------------

### A1. Optimizer pass order: FactorizationRewriter moved after AggKeyDependency + RemoveUnnecessaryDistinct  [P]
- Upstream: src/optimizer/optimizer.cpp:365-381 (order is now ... TopK -> CountRelTable(2nd) ->
  AggKeyDependencyOptimizer -> RemoveUnnecessaryDistinctOptimizer -> FactorizationRewriter ->
  RemoveUnnecessaryOrderByOptimizer -> [CardinalityUpdater for EXPLAIN LOGICAL]).
  v0.21.1 was: ... -> FactorizationRewriter -> AggKeyDependency -> RemoveUnnecessaryDistinct -> RemoveUnnecessaryOrderBy.
- remove_unnecessary_distinct_optimizer.cpp:17-23 RUNTIME_CHECK no FLATTEN in plan; :34 computeFlatSchema
  (was computeFactorizedSchema); chain walk no longer accepts FLATTEN (case removed, ~line 98).
- Optimizer-disabled path (optimizer.cpp:394-409): SchemaPopulator replaced by RemoveFactorizationRewriter +
  CorrelatedSubqueryUnnestSolver + FactorizationRewriter. Ladybug4j has no "optimizer disabled" mode -> N.
- Ladybug4j: optimizer/PassSequence.java:36-61 (FactorizationRewriter at index before
  PlaceholderPass("AggKeyDependencyOptimizer"), RemoveUnnecessaryDistinctOptimizer); the FLATTEN_FREE /
  FACTORIZED checkpoints are attached to the pass before / at FactorizationRewriter (PassSequence.java:66-71),
  so they move automatically, but FLATTEN_FREE will now follow RemoveUnnecessaryDistinctOptimizer.
  RemoveUnnecessaryDistinctOptimizer.java: javadoc "after factorization", `Flatten` accepted in
  scanBelowNonMultiplyingChain, and Factorization.reconstruct(strip(...)) re-factorize step become
  native-divergent / redundant; Flatten case must become a non-chain operator (or unreachable).
- Specs: optimizer/graph-aware "Native pass order" (+ fixtures/native-v47/optimizer/optimizer-fixture-manifest.json
  native pass list), "Validation checkpoints", "Pass trace", "Unnecessary distinct removal" (no text change needed
  beyond v0.22.1 naming), "Factorization after rewrites".
- Results unchanged (distinct removal was already re-factorized). OptimizerTrace golden order changes. Final plan
  shape should be identical for plans Ladybug4j produces; verify with the regenerated optimizer fixtures.

### A2. RemoveUnnecessaryOrderByOptimizer narrowed  [P, R only for WITH-shaped plans]
- remove_unnecessary_order_by_optimizer.cpp:18-27 countsRowsOnly: only fires when EVERY aggregate is COUNT(*)
  (CountStarFunction); :56-64 check; :87-98 a fused top-k LIMIT is now re-emitted as
  LIMIT over a new MULTIPLICITY_REDUCER (was LIMIT directly over the child); :106-125 FILTER is no longer a
  pass-through (stops the search, like default).
- Ladybug4j: optimizer/RemoveUnnecessaryOrderByOptimizer.java (accepts any keyless aggregate; Filter is
  pass-through; OrderBy with limit -> new Limit(skip,limit,child) without MultiplicityReducer).
- Spec: optimizer/graph-aware "Redundant work removal" (second sentence + scenario "Order-by under a keyless
  aggregate") must be narrowed to "only COUNT(*) aggregates, no filter in between, limit over a multiplicity
  reducer".
- Reachability today: an ORDER BY below an aggregate needs WITH ... ORDER BY ... LIMIT, which the binder rejects
  (ProjectionBinder: WITH -> UnsupportedSyntax). So no current query result/golden changes; hand-built-plan unit
  tests of this pass change. Becomes result-relevant (0.21.1 was wrong for SUM/MIN/... and for FILTER) at change 66.

### A3. Cardinality estimator: range selectivity from column min/max  [C, P via join order]
- src/planner/join_order/cardinality_estimator.cpp:320-345 getPropertyMinMax (single-label property, table stats
  present, column exists, not ROW_IDX) -> TableStats::getColumnMinMax (include/storage/stats/table_stats.h:47).
  :349-389 literalToDouble: LITERAL only (non-null), INT8..INT64, UINT8..UINT64, FLOAT, DOUBLE, DATE (days),
  TIMESTAMP* (raw value); anything else -> fallback.
  :394-405 unwrapCast: strips nested single-child FUNCTIONs whose name starts with "CAST".
  :411-487 getRangeSelectivity: ops > >= < <= only; property on either side (literal-on-left flips op);
  if min >= max: decided 1.0/0.0 by comparing min with c; else (max-c)/(max-min) for >,>= and (c-min)/(max-min)
  for <,<= (no distinction between strict and non-strict), clamped to [0,1].
  :523-533 estimateFilter non-equality branch: atLeastOne(childCard * sel) BEFORE the 0.1 fallback.
  NB the product is double and atLeastOne takes uint64_t: implicit double->uint64 truncation, then 0 -> 1.
- min/max provenance: storage/stats/column_stats.cpp:16-96 updateMinMax tracks the same type list (DATE as days,
  TIMESTAMP as int64 micros, all widened to double), nulls skipped; persisted only in storage version >= 48.
  So on v47 fixtures nothing changes; on regenerated v49 fixtures every `prop <op> literal` estimate changes.
- Ladybug4j: optimizer/CardinalityEstimator.java:226-242 (estimateFilter: `atLeastOne(truncate(input *
  NON_EQUALITY_SELECTIVITY))`), planner/PredicateForms (property/literal recognition), optimizer/PlannerStatistics
  + main/PlannerStatisticsCollector (must carry per-column min/max; decoder side is the storage audit).
  Ladybug4j literal types reaching here: INT64 and DATE (folded `date('...')`/DATE literals). CAST unwrap matters
  only if the binder emits CAST over a property (e.g. INT32 column vs INT64 literal) - check UnsupportedCasts.
- Specs: optimizer/graph-aware "Native cardinality estimation" (text says "other predicates 0.1" -> must add the
  min/max rule), storage/planner-statistics "Node-table statistics" (add min/max facts), optimizer "Cost-based join
  order", "Estimates on the final plan" (EstimateAttach uses the same estimateFilter). Change 88 proposal's
  non-goal "using min/max for pruning" is unaffected (this is estimation only).
- Effects: EXPLAIN estimates, cost-based join-order choice, PlannerSipProhibitions ratios (SIP_RATIO tests use
  planner cardinalities), RetainedPlans costs. Results unchanged.

### A4. Lookup join (QUERY_PRIMARY_KEY_LOOKUP) competes with hash join in the join-order DP  [P, C; R if unmapped]
- src/planner/plan/plan_join_order.cpp:1166-1180 planInnerHashJoin: when joinNodes.size()==1, before the
  hash-join candidates, calls tryPlanLookupJoin(subgraph,left,right,...) and the flipped variant.
  :895-920 getBareSingleNodeScan: inner subgraph = exactly one node, no rels; plan root = SCAN_NODE_TABLE of type
  SCAN, no tableDBMap, nodeID == join node ID, single table.
  :922-976 LookupOuterAnalysis / getExtendFanoutUncertainty: per EXTEND/PACKED_EXTEND multiply uncertainty by
  max over inner rel tables x directions of maxDegree / max(avgDegree,1); missing stats or maxDegree==0 -> untrusted.
  :978-1045 analyzeLookupOuterPlan: allowed ops QUERY_PRIMARY_KEY_LOOKUP, SCAN_NODE_TABLE, FILTER, PROJECTION,
  FLATTEN, ORDER_BY, LIMIT, CROSS_PRODUCT, NODE_LABEL_FILTER, INNER HASH_JOIN, UNION_ALL (worst branch), EXTEND;
  anything else (INTERSECT, AGGREGATE, ...) untrusted; extend depth counted.
  :1047-1158 tryPlanLookupJoin: requires enablePlanOptimizer; single-table join node; factorized outer card <=
  LOOKUP_JOIN_MAX_OUTER_CARDINALITY (1024); table has a primary-key index (NodeTable::tryGetPrimaryKeyIndex);
  key evaluable in outer schema; outer copy flattened (appendFlattens all groups) and numProbes = flattened
  cardinality <= 1024; properties = join node properties minus internal ID minus those already in outer scope,
  must be non-empty and exist in the table; trusted and maxExtendDepth <= LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH (2);
  numProbes * uncertainty < innerPlan cardinality; cost = CostModel::computeLookupJoinCost = outer.cost + numProbes
  (cost_model.cpp:51-53) and must be < maxCost; builds LogicalQueryPrimaryKeyLookup(tableID, nodeID, properties,
  key, outputGroupPos, outer) with cardinality numProbes, then the newly matched filters; added to the subgraph's
  plans (competes in retention).
  Knobs: include/common/constants.h:183 LOOKUP_JOIN_MAX_OUTER_CARDINALITY = 1024, :189 LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH = 2.
  logical_query_primary_key_lookup.cpp:26-44 schema now uses insertToGroupAndScopeMayRepeat (key already bound).
  logical_plan_util.cpp:62-65,110-114 plan encoding gains "LKP(<printing expressions>)".
- Ladybug4j: planner/JoinOrderEnumerator.java:302-345 planInnerHashJoin/addHashJoin (no lookup candidate);
  planner/LogicalOperator (no lookup record; LogicalOperatorType QUERY_PRIMARY_KEY_LOOKUP exists only as a type);
  optimizer/NativeCostModel (no computeLookupJoinCost); planner/CostBasedRetention/RetainedPlans; processor
  PhysicalMapper (no QUERY_PRIMARY_KEY_LOOKUP mapping; PhysicalOperatorType INDEX_LOOKUP exists).
  Native decision uses native facts only: "PK index exists" is true for every normal node table, independent of
  Ladybug4j's NATIVE/REBUILT/SCAN index mode; Ladybug4j must reproduce the plan choice and then execute it via its
  own index mode (or fail with a stable unsupported diagnostic at mapping, which would turn currently-supported
  queries into unsupported ones once v49 stats make outer sides small).
- Specs: optimizer/graph-aware "Cost-based join order", "Native cost model" (add lookup cost), planner/logical-query
  "Join-order alternatives", "Native-shaped logical operators", processor/pipeline-runtime "Implemented physical
  operators"/"Mapped but deferred operators fail at mapping", optimizable-plan "Cost-aware join-order retention".
- Needs rel direction stats maxDegree/avgDegree (Ladybug4j PlannerStatistics has numRows, active bound nodes, max
  degree). Expect benchmark plans with a small (<=1024 flat rows) outer side joined to a bare node scan carrying
  unfetched properties (e.g. a person payload fetch after a PK-equality start) to switch to LKP.

### A5. Intersect SIP: PROHIBIT -> PROHIBIT_PROBE_TO_BUILD plus new build-to-probe masks  [P]
- src/planner/plan/append_join.cpp:136-139 appendIntersect: ratio > SIP_RATIO now sets PROHIBIT_PROBE_TO_BUILD
  (was PROHIBIT).
- src/optimizer/acc_hash_join_optimizer.cpp:183-185 (end of rewrite) collectSemiMaskTargets + applyIntersectBuildToProbeSIP;
  :535-560 tryBuildToProbeIntersectSIP: for each build i, scan-node candidates of keyNodeID(i-1) under the probe
  root, minus scans already masked anywhere in the plan; sanityCheck SCAN_NODE; append a SemiMasker(NODE,
  SCAN_NODE) on build child i; if any applied: position ON_BUILD, dependency BUILD_DEPENDS_ON_PROBE, direction
  BUILD_TO_PROBE. :562-584 runs bottom-up over INTERSECTs with PROHIBIT_PROBE_TO_BUILD only, after all other SIP.
  :586-598 visitIntersect switch made explicit (PROHIBIT and PROHIBIT_PROBE_TO_BUILD return).
  processor/map/map_intersect.cpp:21-25,56-58 maps the probe child first when BUILD_DEPENDS_ON_PROBE.
- Ladybug4j: optimizer/PlannerSipProhibitions.java:87-103 (sets PROHIBIT for intersections), javadoc :28-31;
  optimizer/HashJoinSipOptimizer.java:179-216 (intersection probe-to-build only; declines both prohibitions).
  Processor Intersect is PLACEHOLDER, so only plans/EXPLAIN/trace change (and mask pipeline dependencies once
  change 53 lands).
- Specs: optimizer/graph-aware "Planner SIP prohibitions", "Semi-mask SIP selection", "Semi-mask targets and
  thresholds"; planner/logical-query "Hash-join and intersection SIP information".

### A6. WCOJ intersect candidates use rel endpoints  [P]
- src/planner/plan/plan_join_order.cpp:515-530 populateIntersectRelCandidates: src/dst "connected" now tested
  against SubqueryGraph::getNodesSelectorWithRelEndpoints() (binder/query/query_graph.cpp:100-121, node bits OR
  endpoints of selected rels) instead of queryNodesSelector. Matters for subgraphs containing rels whose
  endpoints are not node-selected (planRelScan base subgraphs plan_join_order.cpp:429-432, INL-join subgraphs
  :812, :877). Such a rel is now treated as closing (skipped) or the intersect node changes.
  (:613-631 hasOnlyBareScanPlans / :652-690 bare-node absorption only inside CORRELATED subqueries -> out of scope.)
- Ladybug4j: planner/JoinOrderEnumerator.java:352-372 planWorstCaseOptimalJoin uses right.hasNode(src/dst)
  (node bits only); planner/SubqueryGraph.java:118 already has the endpoint-aware set for
  getNodePositionsIgnoringNodeSelector.
- Specs: planner/logical-query "Join-order alternatives", "Native enumeration limits"; enumeration golden
  (JoinOrderEnumerationTest) for cyclic patterns may change.

### A7. Binder: COUNT over a primary key is rewritten to COUNT over the internal ID  [P, C; column names kept]
- src/binder/bind_expression/bind_function_expression.cpp:179-233 rewritePrimaryKeyToInternalID, applied at :240-245
  for function name COUNT (also COUNT(DISTINCT ...), since distinctness is separate): child is a single-label
  PROPERTY that isPrimaryKey(), its raw variable is in scope and is a node pattern with one entry of
  NODE_TABLE_ENTRY whose ID equals the property's table, entry is the active catalog's own entry, no scan
  function / referenced entry / foreign DB / storage string / StorageFormat NONE, storage manager has the table
  and NodeTable::tryGetPrimaryKeyIndex() != null. Replacement = copy of node internal ID with alias =
  property.toString() (so COUNT(p.ID) still renders/names "COUNT(p.ID)"), unique name becomes
  COUNT(<p unique>._ID) (same as COUNT(p)).
  count_rel_table_optimizer.cpp:1988-1990 (distinct count rewrite) now also accepts the internal-ID key.
- Ladybug4j: binder/ExpressionBinder.java:279-317 bindAggregateFunction (only node/rel -> internal ID rewrite);
  downstream: planner PropertyCollector (no p.ID scan property), ProjectionPushDown, hash-aggregate keys,
  optimizer RemoveUnnecessaryDistinct/CountRelTable patterns.
- Specs: binder/query-binding "Aggregate and grouping analysis" ("A node or relationship COUNT argument SHALL
  count its internal ID" -> extend to single-table primary keys), "Expression identity and metadata" (unique
  names), "Native column names and result schema" (unchanged names). Benchmark query 11
  (`COUNT(DISTINCT p.ID)`) and query 21 (`COUNT(p.ID) > 0`, error scenario) bind differently; Q11's plan stops
  scanning p.ID and aggregates on the internal ID (EXPLAIN + work counters change, results identical).
  Must apply regardless of Ladybug4j's index mode (native condition is "table has a PK index", true for all normal
  native node tables).

### A8. Binder: ORDER BY after aggregation/DISTINCT sees aliased items also by their text  [R (accepts more), E]
- src/binder/bind/bind_projection_clause.cpp:250-277 addOrderByNamesToScope (called :332): scope gets alias for
  aliased items, parsed text for unaliased ones, alias-or-expr-text for `*`/`a.*` expansions; then each aliased
  item is ALSO added under its parsed text unless that text is already in scope or reads a variable name equal to
  one of this projection's aliases. 0.21.1 added only alias-or-text (bind_projection_clause.cpp:235-243 @0.21.1).
  Consequence: `RETURN DISTINCT a.name AS n ORDER BY a.name` and `RETURN count(*) AS c ORDER BY count(*)` now
  bind to the projected item; 0.21.1 failed (e.g. "Variable a is not in scope." via bindPropertyExpression with
  bindOrderByAfterAggregate) or bound a fresh aggregate.
- Same file :101-110, :113-128, :236-258 (identity-based scope checks for getAggregateExpressions /
  NestedAggCollector) and bind_function_expression.cpp:263-278 (per-projection unique names for aggregates that
  collide with earlier-clause expressions; config.bindingProjectionList): only change behavior when the scope
  holds computed expressions, i.e. after WITH -> N in current scope (relevant at change 66). Nested-aggregation
  message text unchanged.
- Ladybug4j: binder/ProjectionBinder.java:138-156 (scope = alias.orElse(rawName)), :211-244 alias-based checks.
- Spec: binder/query-binding "Projection, ordering, and limit" (+ binder compatibility corpus entries that expect
  the old error).

### A9. Parser: negative number literal raw name keeps the sign  [P (AST goldens), E/rendering edge cases]
- src/parser/transform/transform_expression.cpp:669-701 transformIntegerLiteral/transformDoubleLiteral now use the
  signed `text` (sign prefix when an odd number of unary minuses, digits only otherwise) as raw name instead of
  ctx.getText() (unsigned digits). `-5` -> "-5", `--2` -> "2", `- 3.5` -> "-3.5".
- Ladybug4j: parser/Transformer.java:639-655 transformNumberLiteral (javadoc "raw name is the unsigned literal
  text even when negative, as in native"); test parser/src/test/.../LiteralTransformTest.java:81-88 asserts "5".
- Spec: parser/cypher "Native raw names and aliases", "Identifiers and literals follow native rules".
  Bound literal renderings come from the value (LiteralExpression::toStringInternal), so column names of bound
  literals are unchanged; the raw name shows in parsed-AST goldens, ORDER BY-after-aggregate text matching, and
  operator raw names built by concatenation (Transformer.java:381, :494, :522).

### A10. Rel direction degree statistics: visibility-aware summary  [N on clean fixtures; C if deletions persist]
- src/storage/stats/planner_stats.cpp:21-33 uses RelTable::getDegreeSummary (rel_table.cpp:1080-1089) built on
  forEachDegree (rel_table.cpp:1013-1070) + addPersistentDegrees (:834-876): when a persistent CSR group is not
  fully visible, deleted rows are subtracted per node (or visible rows counted per region). 0.21.1 summed raw CSR
  lengths. Same formula for avgDegree/maxDegree/numActiveBoundNodes/boundKeysUnique otherwise.
- Ladybug4j: main/PlannerStatisticsCollector.java (degrees from CSR header lengths). Identical for checkpointed
  groups without deletion version info; verify on the v49 statistics fixture (storage/planner-statistics
  "Relationship direction statistics").

### A11. LogicalOperatorType / PhysicalOperatorType enums gain GROUPED_REACHABLE_COUNT  [P (codes)]
- include/planner/operator/logical_operator.h:50 inserted after FLATTEN: native ordinals of HASH_JOIN and every
  later type shift by +1 (63 types). include/processor/operator/physical_operator.h:71 same for physical.
  Print names: logical_operator.cpp:71-72, physical_operator.cpp:70-71.
- Ladybug4j: planner/LogicalOperatorType.java (native ordinals as stable codes, "all 62 v0.21.1 operator types";
  HASH_JOIN(31) -> 32 etc.). PhysicalOperatorType.java uses its own explicit codes -> only add the name if the
  mapper must recognize it (deferred).
- The operator itself (CountRelTableOptimizer::tryRewriteGroupedReachableCount, count_rel_table_optimizer.cpp:1734-
  1895; LogicalGroupedReachableCount; processor/operator/scan/grouped_reachable_count.cpp) needs a recursive
  (variable-length WALK) extend -> out of scope; Ladybug4j's PlaceholderPass for the second CountRelTable run stays.
- Spec: planner/logical-query "Native-shaped logical operators" (count of types / ordinals).

### A12. Hash-join build payloads exclude probe-scope expressions  [N - already aligned]
- src/processor/map/map_hash_join.cpp:85-94 payloads -= probe child's in-scope expressions.
- Ladybug4j: processor/PhysicalMapper.java:359-360 already skips `probe.inScope(payload)`. No change; record as
  now-native behavior (was a silent divergence from 0.21.1, which re-read them from the build).

### A13. Hash-join null-key handling  [N in current scope]
- processor/operator/hash_join/join_hash_table.cpp:27-82 (compact a copy of the unflat key selection; flat null key
  -> append nothing), :180-183 (drop stale chain on flat null probe key); hash_join_probe.cpp:51-56,127-132
  (removed save/restore and LEFT-join sel-size hack). Fixes for nullable keys (LEFT/OPTIONAL). Inner joins on
  scanned internal IDs never see null keys. Ladybug4j processor/id-hash-join "Null keys never match" unchanged.

### A14. BoolFoldingOptimizer rewrite  [N for AND-only predicates; relevant from change 60]
- src/optimizer/bool_folding_optimizer.cpp:29-71 complements by unique name (IS_NULL/IS_NOT_NULL always;
  p/NOT p only where NULL counts as false); :82-123 rebuilds AND/OR left-deep via boolOperator; :151-282 foldBool
  with nullAsFalse (true under the filter and through AND/OR, false under NOT; NOT NULL stays NULL; NOT(NOT x)
  folds x; nested ANDs/ORs flattened; OR(NULL,x)->x only where NULL counts false; OR(p,NOT p) no longer folded);
  :304-311 empty result only if the child has no updates; include/optimizer/bool_folding_optimizer.h:18-30.
  filter_push_down_optimizer.cpp:~87 keeps the filter over writes.
- Ladybug4j: optimizer/BoolFoldingOptimizer.java + planner/BooleanFolding.java fold whole predicates only.
  With only AND bindable, and the binder already dropping literal true/false AND operands
  (expression_binder.cpp simplifyBooleanExpression; Java ExpressionBinder.java:513-530), the reachable inputs
  (AND with NULL operands) fold identically: NULL under the filter -> false -> empty result. No observable change.
  Spec optimizer/graph-aware "Boolean folding" should still be re-pinned to the 0.22.1 rules when NOT/OR/IS NULL land.

### A15. LimitPushDownOptimizer nested-limit demand  [N for a single LIMIT]
- src/optimizer/limit_push_down_optimizer.cpp:44-66: a LIMIT seen above another keeps demand = skip+limit of the
  outer as a cap (min with own limit), skip reset; a non-literal SKIP now clears the cap (0.21.1 kept the limit
  with skip 0 - a bug). With one literal SKIP/LIMIT (all Ladybug4j can bind, no parameters) the recorded distinct
  skip/limit is unchanged. Ladybug4j LimitPushDownOptimizer.java; spec "Limit pushdown into distinct" unchanged
  until WITH (66) / parameters (92).

### A16. Execution-only changes with no Ladybug4j observable effect  [N]
- Operator local-state clears for pooled physical plans (base_aggregate.cpp:26, base_aggregate_scan.cpp:11,
  hash_aggregate.cpp:240-243, hash_aggregate_scan.cpp:10, simple_aggregate.cpp:245-246, order_by.cpp:21-22,
  order_by_scan.cpp:12-13, top_k.cpp:262-263, top_k_scanner.cpp:8-9, hash_join_build.cpp:29-33,
  hash_join_probe.cpp:19-21, result_collector.cpp:25-29, scan_table.cpp:142, union_all_scan.cpp:48-49,
  query_primary_key_lookup.cpp:30-31) and the plan pool in main/client_context.cpp:668-740,810-870
  (physical_plan_pool_per_thread setting, settings.cpp:340-353, db_config.h:32).
- scan_rel_table.cpp:100-103 getFilteredOutputSize sets the output state unflat before the neighbour-mask filter;
  :301,:321 releaseScanPin at end. Ladybug4j ScanRelTable owns its own state handling.
- processor.cpp:17-25 + processor_task.cpp narrowToSingleMorselSource (single-threaded tiny FTableScan tasks);
  task_scheduler.cpp inline execution / busy-thread cap. Scheduling only.
- factorized_table.cpp:14-60,151-176 lazy zeroing of data blocks (zero-on-claim, 4096-byte granules).
- physical_operator.cpp:247-261 profiler disabled fast path.
- map_aggregate.cpp:219-226 packed filtered count falls back when inputs are not in the packed child schema
  (PACKED_FILTERED_COUNT not implemented in Ladybug4j).
- planner/plan/append_join.cpp:19-23,43,104 "Unable to construct a hash join without any join condition."
  RuntimeException guard: unreachable for Ladybug4j plans (node-ID keys always present).

### A17. Function registry / matching text  [E only for new names]
- function_collection.cpp:128 LIST_MIN, LIST_MAX; :136 LIST_HAS_ANY (new list_has_any.cpp). Ladybug4j keeps
  function/src/main/resources/.../native-function-names-v0.21.1.txt so natively known names fail with
  UnsupportedBuiltin instead of "does not exist": the list must gain these three names (and be renamed for v0.22.1);
  otherwise `RETURN list_min(...)` reports the wrong diagnostic.
- built_in_function_utils.cpp:606-608 mismatch message gains "Hint: pass a projected graph name created by CALL
  PROJECT_GRAPH(...).\n" only when the expected-signature text contains "graph_name"; include/function/function.h
  signatureToString renders parameterNames/parameterTypes when set - no .cpp in src sets them, so
  getFunctionMatchFailureMsg text for Ladybug4j's functions is unchanged (function/FunctionMismatchException).
- vector_cast_functions.cpp:288-301 hasImplicitCast STRING -> UUID is now implicit. Ladybug4j function/CastRules
  hasImplicitCast mirrors 0.21.1; UUID is not a bindable type yet (change 83), so N now; update CastRules when UUID lands.

### A18. Arrow (native ArrowRowBatch) null handling  [N for Ladybug4j export]
- common/arrow/arrow_row_batch.cpp:599-745: null STRUCT/NODE/REL/RECURSIVE_REL append a null to every child;
  null INTERNAL_ID appends null offset/table children (:611-619); null ARRAY appends element nulls; null UNION
  points at a null in child 0; UUID null uses the STRING layout under fallbackExtensionTypes. Type mapping
  (arrow_converter.cpp) unchanged.
- Ladybug4j main/client/ArrowExport is its own producer; spec main/arrow-export "Logical type mapping" declares
  INTERNAL_ID as struct with non-nullable children. Internal-ID nulls only arise from OPTIONAL MATCH (unsupported),
  so N now; when nullable internal IDs appear (change 68), native shape = parent null + child null bits, children
  length == parent length.

### A19. Constant folding guard  [N for scalars]
- expression_evaluator/expression_evaluator_utils.cpp:15-126 + binder expression_binder.cpp:188, :383-391
  tryFoldExpression: a constant is not folded when its nested (LIST/STRUCT) value count exceeds
  MAX_FOLDED_NESTED_VALUES and exceeds the expression size; evaluation errors still throw at bind. Scalars always
  fold (count 0). Ladybug4j binder/ConstantFolder unchanged; spec "Bind-time constant folding" unchanged.

### A20. Constants / knobs
- include/common/constants.h: only the two lookup-join knobs (A4). SIP_RATIO, selectivities, enumeration limits,
  build penalty unchanged. include/common/types/string_t.h MAX_LENGTH = UINT32_MAX (used by repeat()).

### A21. Error/exception text in implemented paths
- date_t.cpp:348-350, uuid.cpp, cast_from_string_functions.cpp, cast_string_non_nested_functions.cpp:60-61,
  timestamp_t.h:121-124: std::string(str,len) -> safeCStringToString; identical text except null-pointer empty
  strings (previously UB). Ladybug4j function/scalar/DateParser message unchanged.
- No other changed message text in binder/parser/expression paths Ladybug4j implements (common/exception/* and
  message.cpp identical). New texts are in out-of-scope features (see B).

---------------------------------------------------------------------------------------------------
### B. Out of scope (considered, not implemented by Ladybug4j) - one line each
---------------------------------------------------------------------------------------------------
- GROUPED_REACHABLE_COUNT rewrite/operator (count_rel_table_optimizer.cpp:1536-1895, map_grouped_reachable_count.cpp, grouped_reachable_count.cpp): variable-length paths.
- count_rel_table.cpp processor rewrite (CountRelTable processor is PLACEHOLDER) and rel_table getNumVisibleRels.
- RemoveUnnecessaryJoinOptimizer NULL-key guard for LEFT/MARK/optional accumulate (remove_unnecessary_join_optimizer.cpp:30-107,130,137): only INNER joins in Ladybug4j.
- plan_subquery.cpp: scalar-seeded / property-seeded correlated chains (:1241-1530), enablePlanOptimizer bails (:131,:648,:886): subqueries.
- plan_join_order.cpp:613-690 bare-node absorption in correlated WCOJ.
- append_extend.cpp:187-199 recursive rel _ID duplicate projection (ANY graphs, recursive patterns).
- append_unwind.cpp:17-23 UNWIND constant folding via tryEvaluate.
- Binder arithmetic identity simplification x+0, x-0, x*1, x/1 (expression_binder.cpp:214-281): arithmetic unsupported (change 60).
- Binder CASE result-type unification (bind_case_expression.cpp): CASE unsupported.
- Binder rand()/gen_random_uuid() per-call unique names (bind_function_expression.cpp:147-152).
- Binder scope-identity guards in simplifyExpression/NOT (expression_binder.cpp:196-199, :294): WITH-only effect.
- Binder WITH-projection aggregate name dedup / identity nested-agg checks (A8 second bullet).
- bind_graph_pattern.cpp: detached-database tolerance (:42-51), path alias for WITH * (:89-92), ANY-graph label LIST type (:489-501).
- bind_ddl.cpp, bind_updating_clause.cpp, bind_copy_from.cpp, bind_file_scan.cpp, property_definition.cpp hasDefault: DDL/DML/COPY/file scans.
- bind_lambda_expression.cpp, lambda_evaluator.cpp, list_slice_info.cpp, list_* functions (agg, contains, filter, slice, sort, transform, quantifiers, has_any, min/max): lists/lambdas.
- collect.cpp:186-196 COLLECT empty-group -> empty list: COLLECT unsupported.
- String functions repeat() length check, lpad/rpad (base_pad_function.cpp), concat_ws, regexp_* bind data, split_part, string_split: unsupported functions.
- length_function.cpp:47-49 new BinderException text for LENGTH(non-path): path functions unsupported.
- id_function.cpp comment-only.
- GDS (gds_utils, output_writer, variable_length_path, rj_output_writer): algorithms.
- vector_cast STRING->UUID implicit cast (A17): UUID unsupported.
- types.cpp:62-80 insertDecimalPoint negative fix: DECIMAL printing (change 65).
- value_vector.cpp: struct null propagation to fields (:501-537), WAL num_values guard (:440-448), list copy null fix (:646): nested types / WAL replay.
- common/arrow/arrow_array_scan.cpp, arrow_null_mask_tree.cpp: Arrow import.
- Enum toString switch cleanups (common/enums/*.cpp): no behavior change; ScanSourceType gains TABLE_FUNC/PARAM strings; StorageFormat LANCE + toString.
- File system syncParentDirectory, task scheduler inline execution, transaction/transaction_manager changes: writes / scheduling.
- main/: plan-cache staleness via catalog planVersion, parameter rebind (client_context.cpp:412-455, prepared_statement.cpp:81), InternalCatalogFlagGuard, attached/foreign database manager rework, physical plan pool: parameters / multi-DB / plan caching.
- Parser StandaloneCallRewriter reset, StatementReadWriteAnalyzer ATTACH/DETACH/IMPORT as writes: unsupported statements.
- processor DDL (drop, create_index), persistent (copy_to, merge, batch inserts, set_executor, csv/parquet readers/writers), detach_database, import_db, partition_routing: writes/IO.
- path_property_probe.cpp, scan_multi_rel_tables.cpp, reachable_count.cpp, intersect.cpp operator internals, cross_product.cpp, map_extend.cpp recursive mapping, map_expressions_scan.cpp: unimplemented operators.
- scan_node_table.cpp / scan_rel_table.cpp external-table hooks (lance), columnar base tables: foreign/columnar tables.
- c_api, extension_manager, catalog/* (catalog decoding belongs to the storage/format audit).

---------------------------------------------------------------------------------------------------
### C. Spec/text locations that name v0.21.1 behavior and will need a delta (non-exhaustive)
- optimizer/graph-aware: Native pass order; Native cardinality estimation; Native cost model; Cost-based join
  order; Planner SIP prohibitions; Semi-mask SIP selection; Redundant work removal; Unnecessary distinct removal.
- planner/logical-query: Native-shaped logical operators (enum/ordinals, lookup operator); Join-order alternatives;
  Hash-join and intersection SIP information.
- binder/query-binding: Aggregate and grouping analysis (COUNT PK rewrite); Projection, ordering, and limit (ORDER
  BY names); Expression identity and metadata.
- parser/cypher: Native raw names and aliases (signed literal raw name).
- storage/planner-statistics: Node-table statistics (min/max), Relationship direction statistics (visibility).
- processor/pipeline-runtime: Implemented / deferred physical operators (QUERY_PRIMARY_KEY_LOOKUP).
