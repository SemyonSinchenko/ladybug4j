# Design

## Context

Stages 01-05 deliver the pinned toolchain and oracle tooling, native-shaped contracts with explicit placeholders, F0 page/header inspection (`storage`: `DatabaseHeader`, `PageFile`, `PageRange`, `FormatReader`), W0 WAL inspection, and the execution memory model. `DatabaseHeader` already exposes the validated catalog and metadata `PageRange`s, and `common.compat.ser.FormatReader` already decodes the version-47 primitive serialization. The `catalog` module holds stage-02 name-level placeholders (`CatalogEntry`, `CatalogEntryId`, `CatalogEntryKind`, `CatalogSchema`, `NestedTypes`, `ExtensionTypes`). Stage 06 turns the catalog and storage-metadata contracts into the F1 metadata slice. See `proposal.md` for motivation and `specs/catalog/native-metadata-read/spec.md` for behavior.

Native facts confirmed against the pinned `v0.21.1` checkout, all fixture-establishable:

- The catalog section is the byte stream flushed at `Checkpointer::serializeCatalog` into `DatabaseHeader.catalogPageRange`; the metadata section is `Checkpointer::serializeMetadata` output at `metadataPageRange`, ending with the serialized page manager.
- `Catalog::deserialize` reads ten consecutive `CatalogSet`s: tables, sequences, functions, types, indexes, macros, internal tables, internal sequences, internal functions, graphs. Each set is `nextOID` (`oid_t`, uint64) plus `numEntries` (uint64) plus that many entries. `writeDebuggingInfo` writes nothing in normal non-`DESER_DEBUG` builds, so the on-disk frames are pure fields.
- Each entry is a one-byte `CatalogEntryType` tag, then name, OID, `hasParent_` flag, then kind payload. On-disk tags: `NODE_TABLE_ENTRY` 0, `REL_GROUP_ENTRY` 2, `SCALAR_MACRO_ENTRY` 10, `SEQUENCE_ENTRY` 40, `TYPE_ENTRY` 41, `INDEX_ENTRY` 42, `GRAPH_ENTRY` 50. Function entries (20-26), `FOREIGN_TABLE_ENTRY` 4, and `DUMMY_ENTRY` 100 are never serialized (`CatalogSet::serialize` skips them; `DUMMY` hits native `UNREACHABLE`).
- Table entries carry comment, `PropertyDefinitionCollection` (`nextColumnID`, `nextPropertyID`, an ordered map of property definitions keyed by property ID, an unordered property-to-column map; each definition additionally embeds a serialized default-expression frame: name, logical type, then a full recursive `ParsedExpression` — expression type, alias, raw name, recursive children, per-type payload, where the `LITERAL` payload is a typed `Value` frame and plain `CREATE` writes `LITERAL NULL`), then node or rel-group payload. Node payload: primary key name, `sortedByProperties` (v>=43), CSR flag and epoch (v>=44), storage string, storage format (v>=41), partitioning (v>=46, with list partition keys v>=47), partition-child reference (v>=46). Rel-group payload: both endpoint multiplicities, storage direction, storage string, optional scan-function flag, `RelTableCatalogInfo` vector (node pair, OID, per-info multiplicities gated v>=42), storage format (v>=41), CSR-sorted-by-dest and epoch (v>=45).
- `LogicalType` is type ID, physical type, category, then extra info selected by physical type; scalar extras are fully bounded (decimal: two uint32s). `IndexCatalogEntry` is a type-name string, table ID, index-name string, property-ID vector, and an explicitly sized opaque aux buffer.
- `StorageManager::serialize` writes node tables sorted by table ID (partitioned parents erased), each `tableID` plus `NodeTable::serialize` (node-group metadata, then per-table index storage info), then rel groups (`relGroupID`, inner-table count, per inner info plus `RelTable::serialize` CSR metadata). The internal catalog set starts at OID `2^63`.

## Goals / Non-Goals

**Goals:**

- Decode the version-47 catalog section into an immutable, validated Java snapshot covering node tables, relationship groups, properties, types, primary keys, directions, multiplicities, index declarations, names, IDs, and dependencies.
- Decode the metadata page range into node-group, column-chunk, compression, statistics, CSR, and index storage-info records sufficient for stages 07-09 to read data without re-deriving layout.
- Preserve every unsupported but decodable fact (partitioned variants, scalar extra type payloads, opaque index buffers, sequence/type/macro/graph entries) with explicit support status and bounded locations.
- Extend the F0 inspection reports with stable catalog/metadata JSON and compare the snapshot against captured native `show_tables` output.
- Keep catalog DDL mutation and catalog transactions as deterministic placeholders.

**Non-Goals:**

- No column-payload, CSR-row, or index-content reads; no compression decode of data pages (stage 07-10 territory).
- No nested (list/array/struct), user-defined, or extension type decoding; those frames are rejected deterministically this stage.
- No catalog transactions, DDL, or entry version chains; no writes to any native artifact.
- No support for other storage versions, `DESER_DEBUG` builds, or big-endian artifacts.
- No query-time catalog binding semantics (stage 12).

## Decisions

### D1: One bounded sequential reader over header page ranges

`storage` gains a `CatalogReader` input that serves the catalog or metadata `PageRange` of the already-validated data file as one virtual little-endian byte stream: page-by-page continuation, absolute source tracking (page index plus in-page offset for every diagnostic), checked lengths and counts before consumption, and hard rejection of reads past the range end. It wraps `FormatReader` primitives; no new serialization code and no data-page access exist on this path. The reader is closeable and holds a `PageFile` lease only while decoding; the decoded snapshot is pure Java heap and keeps no buffers or segments.

Alternative considered: read catalog bytes through FFM segments to reuse kernel loops. Rejected: catalog decoding is cold-path and small (bounded by catalog page count), and the owner/lease ceremony buys nothing here; explicit bounds on a plain byte-cursor reader are easier to verify.

### D2: Wire tags are fixture-established constants; `CatalogEntryKind` keeps its stable codes

The stage-02 `CatalogEntryKind` stable codes (10-70) remain the Java-side identity used by support metadata. Decoding adds one explicit fixture-established mapping from native version-47 tag bytes to kinds, recorded as named constants with their source location (native `catalog_entry_type.h`), never derived from enum ordinals. Unknown tags, function/foreign-table tags that native never serializes, and the unreachable dummy tag fail with a deterministic diagnostic naming the tag and offset. This keeps `StableCode` semantics unchanged while making the wire mapping auditable.

Alternative considered: renumber `CatalogEntryKind` to native ordinals. Rejected: stable codes are already published support identities; coupling them to wire bytes would make every future native tag change a breaking API change.

### D3: Catalog snapshot model mirrors native responsibilities without native object graphs

`Catalog` is an immutable snapshot holding the ten named sets in native order; each set carries its next-OID value, internal-set boundary flag, and entries. Entries keep the native shape: a base record (native tag, name, OID, parent flag) plus one payload record per kind (`NodeTableEntryPayload` with property collection including each property's embedded default-expression frame, primary key, storage fields; `RelGroupEntryPayload` with multiplicities, direction, inner infos; index, sequence, type, macro, graph payloads). Name lookup is case-insensitive per the native `case_insensitive_map` behavior, validated for duplicates at decode time so the snapshot can use plain sorted maps. `CatalogEntryId` gains checked construction from the unsigned OID space (values are stored in the signed two's-complement form already established by stage 02; diagnostics format them as unsigned).

The existing marker interfaces are replaced in the same change: `CatalogEntry` becomes the base record contract, `CatalogSchema` and the contracts registry are updated for read-implemented status, and stage-02 callers (tests, contract catalogs) are updated. Internal APIs may change; no compatibility shims are added.

Alternative considered: a parallel hierarchy of per-kind interfaces with inheritance. Rejected: records plus sealed payloads keep state ownership visible and match the repository Java style.

### D4: Types decode concretely for the benchmark slice and preserve bounded extras

Property logical types decode the three-field version-47 `LogicalType` frame. `INT64`, `STRING`, and `DATE` map to concrete, value-decodable metadata records shared with the stage-04 serialized-type vocabulary (the `storage.wal.SerializedLogicalType` shapes move to or align with one `common.compat` type identity so WAL and catalog do not grow second type vocabularies; the move is mechanical and covered by existing tests). `TIMESTAMP` decodes as a frame with explicit value-unsupported status (metadata-only this stage). Scalar extras with fully source-confirmed bounds (decimal precision/scale) are preserved as opaque, sized, reported metadata. Nested list/array/struct, user-defined, and extension categories fail deterministically through the existing `NestedTypes`/`ExtensionTypes` placeholders with the entry name and bounded byte range in the diagnostic, because their frame grammar depends on child-type decoding that stage 07 does not need.

Physical types are validated against logical types using the fixture-established pairs; a mismatch (for example a string logical type on a fixed-width physical) is a deterministic invalid-format failure, not a reinterpretation.

Alternative considered: fully decode every valid type. Rejected: nested frames require child-type recursion and value semantics this stage explicitly excludes; rejecting with a precise diagnostic follows the placeholder policy.

### D5: Storage metadata decodes into typed records; the page-manager tail stays opaque

`storage` gains `StorageMetadataReader` producing, per node table (validated against the catalog snapshot, native ID-sorted order): node-group metadata (group count, per-group chunked-group facts), per-column `ColumnChunkMetadata` records (page locations and ranges, row counts, compressed sizes, compression metadata identifiers, statistics, visibility/version metadata as decoded or explicitly opaque), and per-table index storage info as a typed `IndexInfo` prefix (name, type, table ID, column IDs, key data types, primary/built-in flags) followed by the size-prefixed opaque storage-info buffer. Per rel group: inner rel-table info plus CSR metadata records (offset/data column chunk metadata, boundary facts, sort direction). The trailing page-manager section is validated as a bounded tail (consumed, uninterpreted) because its layout is checkpoint-internal and no later stage consumes it read-only.

Records carry their source page and offset so reports and stage-07+ readers can navigate. Compression codec internals, CSR row layout, and statistics semantics are decoded at the metadata-record level only; interpreting them for data access is stages 07-10.

Alternative considered: skip the page-manager tail by length arithmetic alone. Rejected: computing its length requires the same header fields we would validate; consuming it through the reader makes truncation and overlap detection free.

### D6: Decode, then validate, then publish, with no partial escape

Decoding is two-phase: structural decode of catalog then metadata (metadata cross-checks against the decoded catalog), then reference validation (every storage table ID exists in the catalog, rel infos resolve to node tables, property/column IDs are dense and in-range, OIDs respect the internal-set boundary, page ranges fit file geometry, no case-insensitive duplicate names, counts consume the section exactly). Only a fully validated snapshot is published; any failure raises a deterministic diagnostic with the offending offset or identifier and closes the reader. Guards assert no data-page read occurs during catalog inspection (the acceptance clause), and leak checks confirm the reader lease discipline through the stage-05 scope model.

### D7: Inspection reporting extends the F0 surface

`FormatInspector.Report` gains `catalog` and `storageMetadata` sections (deterministic field order, entry offsets, support status, unresolved-field list), and `tools.Inspector` renders them; the WAL inspector is untouched. The report states the delivered scope as the F1 catalog/metadata slice on top of F0, with explicit non-claims for payload and query support. A comparison test decodes the fixture database and asserts equality with captured native `CALL show_tables() RETURN *` and schema-declaration output (names, counts, kinds, property types, primary keys, directions, multiplicities, index declarations).

### D8: Fixtures come from the released oracle; negatives are derived deterministically

Fixture generation uses the released `lbug_cli` asset at tag `v0.21.1` (recorded URL and SHA-256 in the manifest, per the native-oracle policy), creating a clean database with the complete benchmark schema and small seeded data, plus schema-only and index-bearing variants. "Both relationship directions" coverage means the two per-direction CSR node-group collections inside each stored relationship table, which the directed benchmark schema already exercises; the catalog-level `storageDirection` field is decoded with both enum values representable, and fixtures record the value(s) the benchmark schema produces. The generator extracts the catalog and metadata page ranges into fixtures and records the header, page geometry, and expected schema facts. Negative fixtures (corrupt table reference, unknown entry tag, truncated entry, trailing bytes, type mismatch) are byte-level mutations of valid fixtures at recorded offsets, applied by a checked-in deterministic script so they are reproducible. A coverage-verification test fails if any required case is missing. Native-fact verification and fixture generation must consult tag `v0.21.1` itself, not the `ladybug/` working tree, which may sit on a newer commit; the manifest records the exact revision used. Manifest format and verification follow the stage-03/04 fixtures.

### D9: Support metadata changes only for behavior delivered here

`CatalogEntry`, `CatalogEntryId`, and `CatalogSchema` become `IMPLEMENTED` for the read-only decode scope with explicit limits in their entries; DDL, transactions, nested types, extension types, and catalog value support for `TIMESTAMP` stay placeholders. `support-matrix.json` and `build-manifest.json` are regenerated from code; the architecture map gains the new catalog/storage contracts. Cross-module dependency direction stays `catalog` -> `common`, `storage` -> `common` plus `catalog` for cross-reference validation (consistent with the native direction), `tools` -> `storage`/`catalog`.

## Risks / Trade-offs

- [Page-spanning entries can hide continuation bugs until a large real database is decoded] -> fixtures intentionally include a schema whose metadata and catalog cross page boundaries, and the reader tracks absolute offsets in every diagnostic.
- [Unsigned OID arithmetic in Java] -> OIDs stay in the established signed-long two's-complement representation with checked unsigned comparisons and unsigned-formatted diagnostics; the internal-set boundary test covers `2^63`.
- [The rel-group decoder version gates must reproduce the v>=41 through v>=47 fields exactly] -> the reader hard-pins version 47 (all gates active, including the v>=42 per-info multiplicity gate) and fixture tests assert each gate field; earlier versions fail at the storage-version gate before entry decoding.
- [Case-insensitive duplicate detection must match native collation] -> one dedicated comparator with fixture coverage for case-variant names; otherwise snapshots use plain maps.
- [Moving the serialized-type vocabulary could churn stage-04 code] -> mechanical relocation covered by existing WAL tests; if the move turns out non-mechanical, the fallback is a shared type-identity record in `common.compat` with adapters, decided during task 2.7 and recorded in this file. The relocation includes the serialized-type SupportEntry (`LBJ-storage-serialized-logical-type`) moving into a common contracts registry, so `support-matrix.json` regeneration is part of the move.
- [Fixture databases contain more entry kinds than the benchmark schema] -> frame-level decoders for sequence/type/macro/graph entries keep parsing exact; their semantics stay placeholders, so coverage never depends on unsupported behavior.

## Migration Plan

Replace the stage-02 catalog placeholder types and their callers in one change, add the catalog/storage readers and records in `catalog` and `storage`, extend the inspector surface, and add fixtures with manifests. No durable Ladybug4j format exists yet; rollback is a source revert. Native artifacts are opened read-only and every test path asserts that hashes are unchanged.

## Open Questions

- Whether the exact statistics/visibility metadata fields are fully source-confirmed for every column type in the fixture set, or whether some fields must be reported as bounded opaque values; resolved task-by-task against the pinned source and recorded in the fixture manifest.

## Resolved During Implementation

- Section tails are not zero-padded in real databases: recycled pages carry stale bytes after the
  flushed stream (verified against the committed stage-03 fixture `fixture-db-multi`, whose catalog
  page ends in timestamp-like stale words, and against fresh oracle databases, whose tails happen
  to be zero). Native never validates the tail. The readers therefore stop at the exact section
  end and treat bytes after it as unverified padding; truncation fails through the checked lengths
  and counts instead. The spec's trailing-bytes scenario was rewritten to the verified contract.
- Node-group chunk vectors and table statistics cover the user property columns only; the
  node-internal-ID column is not part of the chunked group (verified on `fixture-db-multi`: two
  Person properties produce two chunks and two column statistics).
- Rel-group property collections map property 0 (`_ID`) to column 1: column 0 of a relationship
  table is the implicit neighbor-ID column. Column-density validation is table-kind aware.
- `NullChunkData::serialize` writes only its metadata frame (no logical type, no flags), confirmed
  against pinned `column_chunk_data.cpp` and fixture decode.
- `Value::serialize` writes the typed payload unconditionally, including for NULL values (a NULL
  string still serializes its empty body); literal decoding always consumes the payload bytes.
- `StorageManager::serialize` (v0.21.1 `storage_manager.cpp`) erases only partitioned parents and
  serializes partition children inline into the main metadata section via their own storage
  managers; only remotely-routed partitions (routing-hook claimed) are skipped. The metadata reader
  therefore decodes partition children like any node table instead of rejecting them.
- Page-manager free lists legitimately reserve ranges beyond the current file end (pre-grown free
  space), so free-range validation is boundedness and pairwise disjointness only; no file-geometry
  bound applies.
- Snapshot records that carry opaque byte arrays (HyperLogLog slots, index storage and aux buffers)
  implement content equality; identity equality would break the repeated-decode snapshot contract.
- The name fold of native `case_insensitive_map` folds exactly ASCII `A-Z`; one shared comparator
  (`catalog.CatalogNames`) implements it for duplicate validation, lookup, and reports.
