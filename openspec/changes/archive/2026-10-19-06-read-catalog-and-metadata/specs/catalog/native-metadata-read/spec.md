# Spec Delta

## Purpose

Defines read-only decoding of Ladybug v0.21.1 (storage-version-47) catalog and
storage-manager metadata needed to locate the benchmark schema's node tables,
properties, relationships, and indexes, without implying DDL mutation, catalog
transactions, recovery, or any column-payload reading.

## ADDED Requirements

### Requirement: Pinned catalog and metadata scope
The system SHALL decode only the catalog and metadata sections of a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.21.1 storage-version-47 database. It MUST reject other storage versions, pending WAL or shadow artifacts, and non-conforming geometry before exposing decoded content.

#### Scenario: Version-47 catalog is decoded
- **WHEN** the catalog reader opens the catalog page range of a valid v0.21.1 fixture database
- **THEN** it reports the decoded catalog and storage metadata with the prerequisite F0 validation passed

#### Scenario: Wrong storage version is rejected
- **WHEN** the declared storage version is not 47
- **THEN** the reader fails with a deterministic unsupported-format diagnostic and exposes no catalog content

#### Scenario: Pending artifacts block catalog inspection
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database
- **THEN** catalog inspection refuses without mutation, consistent with the W0 open-refusal contract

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
The system SHALL dispatch entries on the version-47 native one-byte entry-type tag using a fixture-established mapping to entry kinds. Unknown tags, tags native code can write only as unreachable dummies, and tags for kinds the native catalog never serializes MUST fail deterministically.

#### Scenario: Every on-disk entry kind is recognized
- **WHEN** fixtures contain node-table, rel-group, macro, sequence, type, index, and graph entries
- **THEN** each entry is dispatched to its kind decoder and reported with its native tag

#### Scenario: Unknown tag is rejected
- **WHEN** an entry header carries a tag not defined by version 47
- **THEN** decoding fails with a deterministic diagnostic naming the byte offset and tag value

#### Scenario: Never-serialized kind is rejected
- **WHEN** an entry header carries a function-entry or foreign-table tag that the native catalog never writes
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of guessing a payload layout

### Requirement: Node-table entry metadata
The system SHALL decode node-table entries with their name, OID, comment, property collection (next column and property IDs, ordered property definitions with names and logical types, and property-to-column ID mapping), primary key name, storage format, and the version-47 table-level fields including partitioning and partition-child references. Property identifiers MUST be in-range (native checkpoint vacuum drops dropped properties and leaves ID holes, which decode preserves); column identifiers MUST be dense and in-range over the table-kind-aware range (node tables `[0, n)`, relationship tables `[1, n]` where column 0 is the implicit neighbor-ID column); property names MUST be duplicate-free under native case-insensitive comparison.

#### Scenario: LDBC node table is decoded
- **WHEN** a fixture node-table entry for a benchmark table is decoded
- **THEN** its properties, logical types, property IDs, column mapping, and primary key name match the fixture manifest

#### Scenario: Duplicate property name is rejected
- **WHEN** a decoded entry declares two properties whose names differ only by case
- **THEN** validation fails with a deterministic duplicate-name diagnostic before snapshot publication

#### Scenario: Unsupported partitioned variant is preserved as a placeholder
- **WHEN** an entry uses a partitioning method outside the benchmark schema
- **THEN** the entry is consumed with its exact frame and reported with explicit unsupported status instead of emulating partition semantics

### Requirement: Property default-expression frames
The system SHALL consume or preserve as bounded unevaluated metadata the default-expression frame embedded in every property definition (a recursive parsed-expression grammar whose literal payload is a typed value frame), keeping decoding aligned with the following fields.

#### Scenario: Property default-expression frames stay aligned
- **WHEN** a property definition embeds its default-expression frame
- **THEN** decoding consumes or bounds the frame without evaluating it and continues aligned with the following fields

### Requirement: Relationship-group entry metadata
The system SHALL decode relationship-group entries with both endpoint multiplicities, storage direction, storage string, storage format, inner relationship-table infos (node-table pair, relationship OID, per-info multiplicities present since storage version 42), and the version-47 CSR sort direction and change epoch. Both storage directions MUST be representable, and each referenced node-table ID MUST resolve within the same catalog snapshot.

#### Scenario: Relationship group with both directions is decoded
- **WHEN** a fixture relationship group covers a pair of node tables
- **THEN** the decoded multiplicities, storage direction, inner OIDs, and node pairs match the fixture manifest

#### Scenario: Unresolvable node reference is rejected
- **WHEN** an inner relationship info references a node-table ID absent from the catalog
- **THEN** validation fails with a deterministic reference diagnostic before snapshot publication

### Requirement: Benchmark logical type decoding
The system SHALL decode the version-47 logical-type frame (logical type ID, physical type, type category, and extra type information) for the benchmark schema types `INT64`, `STRING`, and `DATE` as concrete metadata-only types, and `TIMESTAMP` as a parsed frame with explicit value-unsupported status. A physical type that contradicts its logical type MUST fail deterministically.

#### Scenario: Benchmark types are identified
- **WHEN** fixture entries declare `INT64`, `STRING`, `DATE`, and `TIMESTAMP` properties
- **THEN** each logical type, physical type, and category is reported with `TIMESTAMP` marked value-unsupported

#### Scenario: Contradictory physical type is rejected
- **WHEN** a type frame pairs a logical type with an impossible physical type
- **THEN** decoding fails with a deterministic invalid-format diagnostic instead of reinterpreting the frame

### Requirement: Unconfirmable type frames are preserved or rejected
The system SHALL preserve fully bounded, source-confirmed scalar extra type information without interpretation, and MUST fail deterministically on nested and extension type frames whose boundaries are not established for this stage, reporting the entry name and bounded byte range.

#### Scenario: Bounded scalar extra info is preserved
- **WHEN** a scalar type carries a source-confirmed bounded extra payload such as decimal precision and scale
- **THEN** the payload is preserved and reported as unsupported metadata without being interpreted

#### Scenario: Nested type frame is rejected
- **WHEN** a property type frame uses a nested list, array, struct, or user-defined category
- **THEN** decoding fails with the stable nested-or-extension diagnostic including the entry and bounded byte range

### Requirement: Index entry metadata
The system SHALL decode index entries with their index type name, target table ID, index name, indexed property IDs, and an explicitly sized opaque auxiliary buffer that is retained as bounded bytes and never interpreted in this stage. The presence or absence of index declarations MUST be observable per table.

#### Scenario: Index declarations are decoded
- **WHEN** a fixture catalog declares native index entries of each built-in type
- **THEN** each index reports its type name, table ID, name, property IDs, and auxiliary buffer size without interpreting the buffer

#### Scenario: Absent indexes are distinguishable
- **WHEN** a fixture catalog declares no index entries
- **THEN** the snapshot reports an empty index set rather than an error or a placeholder entry

### Requirement: On-disk entry-kind coverage
The system SHALL consume the exact frame of every entry kind version 47 can persist, so decoding always advances by whole entries. Kinds whose semantics are outside the benchmark path SHALL be decoded at frame level, published as entries with explicit support status, and MUST NOT claim implemented semantics.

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
The decoded catalog SHALL be compared against captured native schema output (`show_tables` and schema declarations) of the fixture database produced by the pinned Ladybug v0.21.1 oracle. Table names, counts, kinds, property types, primary keys, relationship directions and multiplicities, and index declarations MUST agree.

#### Scenario: Catalog agrees with native output
- **WHEN** the fixture database catalog is decoded and compared with captured native `show_tables` output
- **THEN** every table, property, direction, and index declaration matches the native result exactly

### Requirement: Catalog fixture provenance and coverage
The fixture manifest SHALL record the Ladybug v0.21.1 oracle provenance (released asset URL and SHA-256), platform, storage version, generator command, expected schema facts, and hashes. Fixtures SHALL cover the complete benchmark schema, every on-disk entry kind, each supported logical type, indexes present and absent, both relationship directions (the two per-direction CSR collections of each stored relationship table), corrupt references, unknown entry tags, and page-spanning metadata.

#### Scenario: Fixture manifest is verified
- **WHEN** catalog compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching cryptographic hash

#### Scenario: Required coverage is incomplete
- **WHEN** a required entry kind, type, direction, or negative case lacks a fixture
- **THEN** fixture verification fails before the catalog read capability is advertised

## Notes

Non-normative notes from the v0.21.1 source verification; they constrain decoder assumptions and fixture expectations without adding requirements.

- On-disk set facts: the functions set always serializes zero entries (function entries are filtered at serialization and built-ins are re-registered in memory after load); the types set always contains the built-in `JSON` type entry; the graphs set mirrors node tables one-to-one (one graph entry per node table and per partition child). Fixture expected-schema facts must record these counts.
- Ordering: only the property `definitions` map is property-ID-sorted on disk. The property-to-column map and per-set entry iteration serialize in hash order (unordered maps), so decoding must not assume sortedness inside those frames.
- Logical-type extra-info dispatch order is: category `UDT` first (one length-prefixed string), then physical type `LIST`/`ARRAY`/`STRUCT` (recursive child frames), then type ID `DECIMAL` (two uint32s); there is no presence flag.
- Entry-frame version gates are read-side only; writers always emit the current format. Negative fixtures are therefore byte mutations of valid frames at recorded offsets, not alternate writer outputs.
- Native v0.21.1 serializes no per-entry dependency metadata; the proposal's "dependencies" clause is delivered by the cross-reference validation requirement (storage table IDs, relationship infos, ordinals, page ranges), not by a decoded dependency frame.
- `StorageManager::serialize` can write a node-table count that overcounts the serialized bodies in remote-routing deployments (routing-hook skip between count and body); local fixtures are unaffected, and exact-consumption validation treats any count/body mismatch as invalid.
