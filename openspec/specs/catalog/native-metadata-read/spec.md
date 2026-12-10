# native-metadata-read Specification

## Purpose

Defines read-only decoding of Ladybug v0.22.1 (storage-version-49) catalog and
storage-manager metadata needed to locate a database's node tables,
properties, relationships, and indexes, without implying DDL mutation, catalog
transactions, recovery, or any column-payload reading.

## Requirements

### Requirement: Catalog set framing
The system SHALL decode the catalog section as exactly ten consecutive catalog sets in the native order (tables, sequences, functions, types, indexes, macros, internal tables, internal sequences, internal functions, graphs), each set being a next-OID value, a bounded entry count, and exactly that many entries. Set counts, OIDs, and the internal-set OID boundary MUST be validated with checked arithmetic, and every truncated read MUST fail at the range boundary; bytes after the decoded section end are unverified page tail (native page recycling), never interpreted.

#### Scenario: Fixture catalog decodes set by set
- **WHEN** a valid LDBC fixture catalog is decoded
- **THEN** all ten sets are reported in native order with their next-OID values and entry counts

#### Scenario: Truncated set is rejected
- **WHEN** the catalog bytes end before a set's declared entries are consumed
- **THEN** decoding fails with a bounded-input diagnostic and no partial snapshot is published

#### Scenario: Truncated section tail is bounded
- **WHEN** the decoded sets end inside the catalog page range
- **THEN** the remaining page tail is reported as unverified padding without failing, because
  recycled native pages legitimately carry stale bytes there (verified against the committed
  `fixture-db-multi` catalog page tail); truncation instead fails when any declared length or
  count drives a read past the range end

### Requirement: Entry-kind dispatch on native tags
The system SHALL dispatch entries on the version-49 native one-byte entry-type tag using a fixture-established mapping to entry kinds. Unknown tags, tags native code can write only as unreachable dummies, and tags for kinds the native catalog never serializes MUST fail deterministically.

#### Scenario: Every on-disk entry kind is recognized
- **WHEN** fixtures contain node-table, rel-group, macro, sequence, type, index, and graph entries
- **THEN** each entry is dispatched to its kind decoder and reported with its native tag

#### Scenario: Unknown tag is rejected
- **WHEN** an entry header carries a tag not defined by version 49
- **THEN** decoding fails with a deterministic diagnostic naming the byte offset and tag value

#### Scenario: Never-serialized kind is rejected
- **WHEN** an entry header carries a function-entry or foreign-table tag that the native catalog never writes
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of guessing a payload layout

### Requirement: Node-table entry metadata
The system SHALL decode node-table entries with their name, OID, comment, property collection (next column and property IDs, ordered property definitions with names and logical types, and property-to-column ID mapping), primary key name, storage format, and the version-49 table-level fields including partitioning, partition-child references, and the partition child's copy of its parent's encoded LIST key. The storage format code SHALL be one of the native `StorageFormat` codes of `v0.22.1` (`NONE` 0, `ICEBUG_DISK` 1, `LANCE` 2); any other code MUST fail deterministically. Property identifiers MUST be in-range (native checkpoint vacuum drops dropped properties and leaves ID holes, which decode preserves); column identifiers MUST be dense and in-range over the table-kind-aware range (node tables `[0, n)`, relationship tables `[1, n]` where column 0 is the implicit neighbor-ID column); property names MUST be duplicate-free under native case-insensitive comparison.

#### Scenario: LDBC node table is decoded
- **WHEN** a fixture node-table entry for a benchmark table is decoded
- **THEN** its properties, logical types, property IDs, column mapping, and primary key name match the fixture manifest

#### Scenario: Duplicate property name is rejected
- **WHEN** a decoded entry declares two properties whose names differ only by case
- **THEN** validation fails with a deterministic duplicate-name diagnostic before snapshot publication

#### Scenario: Unsupported partitioned variant is preserved as a placeholder
- **WHEN** an entry uses a partitioning method outside the benchmark schema
- **THEN** the entry is consumed with its exact frame and reported with explicit unsupported status instead of emulating partition semantics

#### Scenario: Partition child carries its list key
- **WHEN** a version-49 fixture contains a LIST-partitioned parent table with keyed and unkeyed child tables
- **THEN** each child entry is consumed with its parent table ID, partition index, and encoded LIST key, the key bytes equal the parent's key-to-child map entry for that child, and an unkeyed child reports an empty key

#### Scenario: Externally stored table is reported unsupported
- **WHEN** a node-table or relationship-group entry declares storage format `ICEBUG_DISK` or `LANCE`
- **THEN** the entry is decoded with its storage string and format and reported with explicit unsupported status, and a scan of it fails with the stable unsupported diagnostic before any external file is opened

### Requirement: Property default-expression frames
The system SHALL consume or preserve as bounded unevaluated metadata the default-expression frame embedded in every property definition (a recursive parsed-expression grammar whose literal payload is a typed value frame), keeping decoding aligned with the following fields.

#### Scenario: Property default-expression frames stay aligned
- **WHEN** a property definition embeds its default-expression frame
- **THEN** decoding consumes or bounds the frame without evaluating it and continues aligned with the following fields

### Requirement: Relationship-group entry metadata
The system SHALL decode relationship-group entries with both endpoint multiplicities, storage direction, storage string, storage format, inner relationship-table infos (node-table pair, relationship OID, per-info multiplicities present since storage version 42), and the version-49 CSR sort direction and change epoch. Both storage directions MUST be representable, and each referenced node-table ID MUST resolve within the same catalog snapshot.

#### Scenario: Relationship group with both directions is decoded
- **WHEN** a fixture relationship group covers a pair of node tables
- **THEN** the decoded multiplicities, storage direction, inner OIDs, and node pairs match the fixture manifest

#### Scenario: Unresolvable node reference is rejected
- **WHEN** an inner relationship info references a node-table ID absent from the catalog
- **THEN** validation fails with a deterministic reference diagnostic before snapshot publication

### Requirement: Benchmark logical type decoding
The system SHALL decode the version-49 logical-type frame (logical type ID, physical type, type category, and extra type information) for the baseline types `INT64`, `STRING`, `DATE` and `TIMESTAMP`, and for `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, and `INTERVAL`, as concrete metadata-only types. A physical type that contradicts its logical type MUST fail deterministically.

#### Scenario: Benchmark types are identified
- **WHEN** fixture entries declare `INT64`, `STRING`, `DATE`, and `TIMESTAMP` properties
- **THEN** each logical type, physical type, and category is reported, with `TIMESTAMP` as a query-supported type of physical type `INT64`

#### Scenario: Timestamp units are identified
- **WHEN** fixture entries declare `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` properties
- **THEN** each is reported with its own logical type and physical type `INT64`, and `TIMESTAMP_SEC` keeps that name even when the DDL wrote `TIMESTAMP_S`

#### Scenario: Contradictory physical type is rejected
- **WHEN** a type frame pairs a logical type with an impossible physical type
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of reinterpreting the frame

#### Scenario: INTERVAL is identified
- **WHEN** the catalog of the interval fixture declares an `INTERVAL` property
- **THEN** the property has logical type `INTERVAL` and physical type `INTERVAL`, with no extra type information

### Requirement: Index entry metadata
The system SHALL decode index entries with their index type name, target table ID, index name, indexed property IDs, and an explicitly sized opaque auxiliary buffer that is retained as bounded bytes and never interpreted in this stage. The presence or absence of index declarations MUST be observable per table.

#### Scenario: Index declarations are decoded
- **WHEN** a fixture catalog declares native index entries of each built-in type
- **THEN** each index reports its type name, table ID, name, property IDs, and auxiliary buffer size without interpreting the buffer

#### Scenario: Absent indexes are distinguishable
- **WHEN** a fixture catalog declares no index entries
- **THEN** the snapshot reports an empty index set rather than an error or a placeholder entry

### Requirement: On-disk entry-kind coverage
The system SHALL consume the exact frame of every entry kind version 49 can persist, so decoding always advances by whole entries. Kinds whose semantics are not yet implemented SHALL be decoded at frame level, published as entries with explicit support status, and MUST NOT claim implemented semantics.

#### Scenario: Sequence and graph entries are consumed
- **WHEN** a fixture catalog contains sequence and graph entries beside the benchmark tables
- **THEN** each entry is consumed exactly, reported with its frame fields, and marked with its support status

#### Scenario: Supported-kind operations remain placeholders
- **WHEN** a caller invokes a create, alter, or drop contract on any entry kind
- **THEN** it fails with the stable unsupported-feature diagnostic before any catalog effect

### Requirement: Node table storage metadata discovery
The system SHALL decode the node-table section of the metadata page range in native ID-sorted order, each validated table yielding node-group metadata, per-column chunk metadata (page locations, row counts, compressed sizes, compression metadata, statistics, and visibility/version fields), and per-table index storage info consisting of a typed index-info prefix followed by a bounded opaque buffer that is never interpreted, with source page and offset recorded for every structure.

#### Scenario: Benchmark storage metadata is discovered
- **WHEN** a valid LDBC fixture database is inspected
- **THEN** every node table reports node-group counts, column chunk metadata, and index storage info with source locations

#### Scenario: Metadata spans a page boundary
- **WHEN** a metadata structure continues across a page boundary inside the metadata page range
- **THEN** the reader follows the page continuation and reports the structure with its source page and offset

#### Scenario: Unknown storage table reference is rejected
- **WHEN** the metadata section names a table ID absent from the catalog snapshot
- **THEN** discovery fails with a deterministic reference diagnostic

### Requirement: Relationship storage metadata discovery
The system SHALL decode the relationship-group section of the metadata page range, each group yielding its ID, inner-table count, and per inner relationship table the node-pair info and CSR metadata records including sort direction and boundary facts.

#### Scenario: Relationship CSR metadata is discovered
- **WHEN** a valid fixture relationship group with stored relationship data is decoded
- **THEN** each inner relationship table reports node-pair info and CSR metadata matching the fixture manifest for both storage directions

### Requirement: Page-manager tail validation
The system SHALL consume the page-manager section at the end of the metadata page range as a validated bounded opaque tail without interpretation. Catalog and metadata inspection MUST NOT read any column data payload page.

#### Scenario: Bounded tail is consumed
- **WHEN** a valid metadata page range is decoded
- **THEN** the page-manager tail is consumed exactly and reported as opaque

#### Scenario: Data pages are not read
- **WHEN** catalog and metadata inspection completes on a fixture database
- **THEN** no column data payload page was accessed

### Requirement: Validation before snapshot publication
The system SHALL validate all entry OIDs, next-ID values, property and column ordinals, cross-references between catalog and metadata, page ranges against file geometry, entry counts, and case-insensitive duplicate names before publishing a catalog snapshot. Validation failure MUST publish no snapshot and report a deterministic diagnostic with the offending offset or identifier.

#### Scenario: Corrupt reference fixture is rejected
- **WHEN** a derived fixture contains a relationship info or metadata reference to a nonexistent table ID
- **THEN** validation fails at that reference and no catalog snapshot is exposed

#### Scenario: Valid fixture publishes an immutable snapshot
- **WHEN** a valid fixture database completes decoding and validation
- **THEN** the published snapshot is immutable and equal across repeated reads of the same bytes

### Requirement: Catalog mutation and transaction placeholders
Catalog DDL mutation (create, alter, drop), entry version chains, and catalog transactions SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before allocating durable IDs or touching any file.

#### Scenario: DDL mutation is invoked
- **WHEN** a caller requests catalog entry creation, alteration, or removal
- **THEN** the call fails with the stable diagnostic before any ID allocation, file access, or state change

### Requirement: Stable catalog inspection reporting
The system SHALL expose decoded catalog and storage metadata through deterministic JSON and human-readable inspection reports containing entry names, OIDs, kinds and native tags, logical and physical types, support status, page ranges, source offsets, index declarations, multiplicity and direction facts, and explicitly reported unresolved or unsupported fields. Reports MUST state the delivered compatibility scope and its F0 prerequisite without claiming column-payload or query support.

#### Scenario: JSON output is stable
- **WHEN** the same fixture database is inspected twice by the same implementation version
- **THEN** both reports contain identical fields, values, and ordering

#### Scenario: Unsupported fields are reported explicitly
- **WHEN** a decoded entry contains a preserved-but-unsupported payload
- **THEN** the report names the field, its support status, and its bounded location instead of omitting it

### Requirement: Native-oracle comparison
The decoded catalog SHALL be compared against captured native schema output (`show_tables` and schema declarations) of the fixture database produced by the pinned Ladybug v0.22.1 oracle. Table names, counts, kinds, property types, primary keys, relationship directions and multiplicities, and index declarations MUST agree.

#### Scenario: Catalog agrees with native output
- **WHEN** the fixture database catalog is decoded and compared with captured native `show_tables` output
- **THEN** every table, property, direction, and index declaration matches the native result exactly

### Requirement: Catalog fixture provenance and coverage
The fixture manifest SHALL record the Ladybug v0.22.1 oracle provenance (released asset URL and SHA-256), platform, storage version, generator command, expected schema facts, and hashes. Fixtures SHALL cover the complete benchmark schema, every on-disk entry kind, each supported logical type, indexes present and absent, both relationship directions (the two per-direction CSR collections of each stored relationship table), corrupt references, unknown entry tags, and page-spanning metadata.

#### Scenario: Fixture manifest is verified
- **WHEN** catalog compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching cryptographic hash

#### Scenario: Required coverage is incomplete
- **WHEN** a required entry kind, type, direction, or negative case lacks a fixture
- **THEN** fixture verification fails before the catalog read capability is advertised

### Requirement: Parameterized type frames decode
The system SHALL decode the version-49 extra type information of `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, and `UNION` type frames, recursively, into parameterized logical types. Every declared length, count, and nesting level MUST be bounded by the remaining frame bytes and by a fixed nesting depth before it is acted on. User-defined and extension type frames MUST still fail deterministically, reporting the entry name and bounded byte range.

#### Scenario: Bounded scalar extra info is decoded
- **WHEN** a property declares `DECIMAL(18, 3)`
- **THEN** its decoded type is `DECIMAL(18, 3)` with physical type `INT64`, and the property scans and binds with that type

#### Scenario: Nested type frame is decoded
- **WHEN** a property type frame declares a list, array, struct, map, or union type, including one nested inside another
- **THEN** decoding returns the complete parameterized type with native field names and order, and the frame's physical type matches the contract's physical type for its logical type

#### Scenario: Malformed nested frame is rejected
- **WHEN** a nested type frame declares a field count or name length beyond the remaining bytes, including a `u64` value with its high bit set, nests deeper than the fixed depth, a `MAP` child that is not a two-field `KEY`/`VALUE` struct, or a `UNION` whose first field is not `tag UINT16`
- **THEN** decoding fails with a deterministic invalid-format diagnostic naming the entry and bounded byte range, and no snapshot is published

#### Scenario: User-defined type frame is rejected
- **WHEN** a property type frame uses the user-defined category
- **THEN** decoding fails with the stable extension-type diagnostic including the entry and bounded byte range

### Requirement: Parameterized type declaration fixture
A compatibility fixture written by native `v0.22.1` SHALL declare node properties of type `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, `UNION`, and at least one doubly nested type. Its manifest SHALL record each property's native type name as the oracle reports it.

#### Scenario: Declarations match the oracle
- **WHEN** the catalog of the parameterized-type fixture is decoded
- **THEN** every property's rendered type name equals the native name recorded in the manifest

#### Scenario: Columns stay unsupported for scanning
- **WHEN** a scan of one of the fixture's parameterized-type columns is requested
- **THEN** it fails with the existing stable unsupported diagnostic for that type, before any page of the column is read

### Requirement: Version-49 catalog and metadata scope
The system SHALL decode only the catalog and metadata sections of a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database. It MUST reject other storage versions, pending WAL or shadow artifacts, and non-conforming geometry before exposing decoded content.

#### Scenario: Version-49 catalog is decoded
- **WHEN** the catalog reader opens the catalog page range of a valid v0.22.1 fixture database
- **THEN** it reports the decoded catalog and storage metadata with the prerequisite F0 validation passed

#### Scenario: Wrong storage version is rejected
- **WHEN** the declared storage version is not 49, including the older versions 47 and 48
- **THEN** the reader fails with a deterministic unsupported-format diagnostic and exposes no catalog content

#### Scenario: Pending artifacts block catalog inspection
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database
- **THEN** catalog inspection refuses without mutation, consistent with the W0 open-refusal contract

### Requirement: Table comments
The decoded node table and rel group payloads SHALL keep each table's native comment text, empty when the table has none.

#### Scenario: Uncommented tables
- **WHEN** the benchmark schema catalog is decoded
- **THEN** every table's comment is empty, and `show_tables` returns an empty `comment` for each
