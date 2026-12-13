# inspect Specification

## Purpose

Deterministic, read-only inspection reports of native files, with format, catalog, WAL, node-scan, CSR, and index sections.

## Requirements

### Requirement: Deterministic inspection report
The inspector SHALL produce stable JSON and human-readable reports for successful inspection and for failures, with the same fields and values in deterministic order for the same input and implementation version. Inspection MUST NOT initialize query execution, replay WAL, recover shadow artifacts, or modify native files, and MUST report unresolved payloads only as bounded opaque ranges.

#### Scenario: JSON report is stable
- **WHEN** a valid fixture is inspected twice by the same implementation version
- **THEN** both JSON reports contain the same fields and values in deterministic order

#### Scenario: Opaque payload is encountered
- **WHEN** a validated page range contains content the inspector does not decode
- **THEN** the report identifies it as a bounded opaque range and does not label it as catalog, table, index, or WAL data

#### Scenario: Inspection leaves files unchanged
- **WHEN** any inspection section runs, successfully or with a failure, on a fixture
- **THEN** the hashes of every database, WAL, and shadow file are unchanged and no query execution was initialized

### Requirement: Catalog section
The catalog inspection report SHALL contain entry names, OIDs, kinds and native tags, logical and physical types, support status, page ranges, source offsets, index declarations, multiplicity and direction facts, and every unresolved or unsupported field with its support status and bounded location. It SHALL state the delivered scope without claiming column-payload or query support.

#### Scenario: Catalog report is stable
- **WHEN** the same fixture database is inspected twice by the same implementation version
- **THEN** both catalog reports contain identical fields, values, and ordering

#### Scenario: Unsupported fields are reported explicitly
- **WHEN** a decoded entry contains a preserved-but-unsupported payload
- **THEN** the report names the field, its support status, and its bounded location instead of omitting it

### Requirement: WAL section
The `wal inspect` command SHALL report, in human-readable and JSON form, the scope, header and checksum mode, record offsets and types, payload support status, commit boundary, tail classification, checkpoint status, and stable diagnostics of an explicitly selected WAL artifact, without opening the database for query execution. A W0 report SHALL state the prerequisite F0 status separately and claim no F1, recovery, replay, write, or shadow support.

#### Scenario: WAL report is stable
- **WHEN** the same WAL artifact is inspected twice by the same implementation version
- **THEN** both JSON reports contain the same fields, values, record order, and deterministic field order

#### Scenario: Compatibility claims remain qualified
- **WHEN** a valid WAL is reported as W0-compatible
- **THEN** the report separately states the prerequisite F0 status and makes no F1, recovery, replay, write, or shadow-support claim

### Requirement: Node-scan and CSR sections
The inspection report SHALL contain a node-scan section stating the delivered scope, per-table codec usage, scan counters, and support status, and a CSR section listing the delivered scope, relationship groups and inner tables, stored directions, node-group and header geometry, per-column codec sets, and support status, both deterministic and without reading relationship data pages.

#### Scenario: Inspector reports node-scan and CSR facts
- **WHEN** the inspector runs over a fixture database
- **THEN** the report deterministically states the node-scan scope, per-table codec usage, and support status, and the CSR section names each group, inner table, stored direction, group count, and delivered scope

### Requirement: Index section
The inspection report SHALL contain, per index, its declaration, key type, storage-info form, storage entries and page ranges, tree size where present, capability status, access mode, and unsupported reason. Metadata-only inspection MUST NOT decode index content, and an index of unknown type or layout SHALL be described by its bounded byte size and reason, not decoded.

#### Scenario: Index report is stable
- **WHEN** the inspector runs twice over one fixture database
- **THEN** the index section is byte-identical and names each declaration, storage form, page range, capability, and access mode, and no hash slot or ART tree page is decoded

#### Scenario: Opaque bytes are described, not decoded
- **WHEN** an index has an unknown type or layout
- **THEN** the report names its bounded byte size and unsupported reason without interpreting content
