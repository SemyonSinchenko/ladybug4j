# Spec Delta

## MODIFIED Requirements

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

### Requirement: Relationship-group entry metadata
The system SHALL decode relationship-group entries with both endpoint multiplicities, storage direction, storage string, storage format, inner relationship-table infos (node-table pair, relationship OID, per-info multiplicities present since storage version 42), and the version-49 CSR sort direction and change epoch. Both storage directions MUST be representable, and each referenced node-table ID MUST resolve within the same catalog snapshot.

#### Scenario: Relationship group with both directions is decoded
- **WHEN** a fixture relationship group covers a pair of node tables
- **THEN** the decoded multiplicities, storage direction, inner OIDs, and node pairs match the fixture manifest

#### Scenario: Unresolvable node reference is rejected
- **WHEN** an inner relationship info references a node-table ID absent from the catalog
- **THEN** validation fails with a deterministic reference diagnostic before snapshot publication

### Requirement: Benchmark logical type decoding
The system SHALL decode the version-49 logical-type frame (logical type ID, physical type, type category, and extra type information) for the baseline types `INT64`, `STRING`, and `DATE` as concrete metadata-only types, and `TIMESTAMP` as a parsed frame with explicit value-unsupported status. A physical type that contradicts its logical type MUST fail deterministically.

#### Scenario: Benchmark types are identified
- **WHEN** fixture entries declare `INT64`, `STRING`, `DATE`, and `TIMESTAMP` properties
- **THEN** each logical type, physical type, and category is reported with `TIMESTAMP` marked value-unsupported

#### Scenario: Contradictory physical type is rejected
- **WHEN** a type frame pairs a logical type with an impossible physical type
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of reinterpreting the frame

### Requirement: On-disk entry-kind coverage
The system SHALL consume the exact frame of every entry kind version 49 can persist, so decoding always advances by whole entries. Kinds whose semantics are not yet implemented SHALL be decoded at frame level, published as entries with explicit support status, and MUST NOT claim implemented semantics.

#### Scenario: Sequence and graph entries are consumed
- **WHEN** a fixture catalog contains sequence and graph entries beside the benchmark tables
- **THEN** each entry is consumed exactly, reported with its frame fields, and marked with its support status

#### Scenario: Supported-kind operations remain placeholders
- **WHEN** a caller invokes a create, alter, or drop contract on any entry kind
- **THEN** it fails with the stable unsupported-feature diagnostic before any catalog effect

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
- **THEN** its decoded type is `DECIMAL(18, 3)` with physical type `INT64`, and the property stays unsupported for scanning and binding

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

## ADDED Requirements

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

## REMOVED Requirements

### Requirement: Pinned catalog and metadata scope
**Reason**: Its scenarios name storage version 47; the retargeted scope is stated by the new requirement.
**Migration**: Replaced by `Version-49 catalog and metadata scope`.
