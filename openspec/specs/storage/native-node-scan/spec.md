# native-node-scan Specification

## Purpose

Defines projected, visibility-aware, morsel-driven reading of required version-47 node-table
columns from clean Ladybug v0.21.1 database files: native node-group/chunk/segment geometry, the
required compression codecs, dictionary string decoding into byte-oriented views, committed
visibility and pushed-selection intersection, decode accounting, and the fixture corpus that
proves behavior against the native oracle — without writes, local storage, relationship/CSR
reads, or index content.

## Requirements

### Requirement: Pinned node-column read scope
The system SHALL read node-table columns only from a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.21.1 storage-version-47 database file with no pending WAL or shadow artifacts, treating the file as read-only bytes. Scans MUST refuse pending artifacts and MUST NOT mutate, truncate, or repair the file; file hashes MUST be unchanged after any scan.

#### Scenario: Fixture node table scans
- **WHEN** a projected scan opens a validated fixture database's node table
- **THEN** it produces ordered morsels of decoded values with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block scans
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database
- **THEN** the scan refuses without mutation, consistent with the W0 open-refusal contract

#### Scenario: Scans leave the file unchanged
- **WHEN** any scan, including a failing one, completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Node-group geometry contract
The system SHALL read node tables through the native geometry: node groups of 131,072 rows, checkpointed chunked groups of up to 2,048 rows, and per-column chunk segments. Group indexes, chunked-group start row indexes, chunk counts per column, segment value counts, and segment page ranges MUST be validated against the decoded storage metadata and file geometry before any page is decoded, and a mismatch MUST fail deterministically.

#### Scenario: Multi-group table scans in row order
- **WHEN** a fixture table spans multiple chunked groups and multiple node groups
- **THEN** consecutive morsels cover rows in ascending internal-ID order across all group boundaries

#### Scenario: Geometry mismatch is rejected
- **WHEN** a derived fixture corrupts a segment's declared value count or page range
- **THEN** validation fails with a deterministic diagnostic naming the table, column, group, and source location before decoding

#### Scenario: Scans honor declared group row counts
- **WHEN** a fixture table's declared group row count is smaller than its chunked-group capacity
- **THEN** the scan emits rows only inside the declared range and never invents tail values

### Requirement: Projected morsel scans
The system SHALL expose per-table scans that take a column projection and emit ordered batches of at most 2,048 rows honoring chunked-group boundaries, producing the internal-ID column from the table ID and decoded offsets without reading any page for it. Unprojected columns MUST NOT be decoded, observable through decode counters.

#### Scenario: Full projection matches native output
- **WHEN** all benchmark columns of a fixture node table are scanned
- **THEN** emitted values, including nulls, equal the native oracle's read of the same table

#### Scenario: Partial projection skips column decode
- **WHEN** a scan projects one column of a multi-column table
- **THEN** the decode counters show zero pages and zero values read for unprojected columns

#### Scenario: Internal-ID column is synthesized
- **WHEN** a scan includes the internal-ID column
- **THEN** IDs are dense `(table ID, offset)` pairs derived from group geometry without page reads

### Requirement: Fixed-width value decoding
The system SHALL decode the benchmark fixed-width column types `INT64` and `DATE` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body.

#### Scenario: Values match native output
- **WHEN** fixture `INT64` and `DATE` columns are scanned with nulls present
- **THEN** every decoded value and null marker equals the native oracle's query result

#### Scenario: Undecodable pairing is refused
- **WHEN** a fixture column carries a logical type whose value body is unsupported
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

### Requirement: Required codec decoding
The system SHALL decode the version-47 compression codecs required by benchmark fixtures — uncompressed, constant, integer bit-packing, and boolean bit-packing — reproducing native values exactly, and decode null side-chunks into inverted-validity masks. Bit-packing layout (per-32-value chunks, in-stream bit widths, frame-of-reference offsets), values-per-page, and zero-page constant segments MUST follow the pinned source, and a codec code outside the required set MUST fail deterministically.

#### Scenario: Each required codec decodes correctly
- **WHEN** fixtures containing uncompressed, constant, integer bit-packed, and boolean bit-packed segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unsupported codec is rejected
- **WHEN** a segment declares a compression code outside the required set
- **THEN** the scan fails with a deterministic diagnostic naming the codec and source location

#### Scenario: Corrupt packed payload is rejected
- **WHEN** a derived negative fixture corrupts packed bytes or a frame-of-reference header
- **THEN** decoding fails deterministically instead of producing values

### Requirement: Dictionary string decoding
The system SHALL decode string columns from their index, dictionary-offset, and dictionary-data sub-chunks into byte-oriented UTF-8 string views without materializing Java string objects during scans. Dictionary offsets MUST be validated as monotonic and within the data buffer before use, nulls MUST be preserved, and strings crossing page boundaries MUST decode intact.

#### Scenario: String values are byte-exact
- **WHEN** a fixture string column is scanned
- **THEN** each non-null value's UTF-8 bytes equal the native oracle's output byte-for-byte

#### Scenario: Strings cross page boundaries
- **WHEN** fixture strings cause dictionary data to span pages
- **THEN** all values decode intact

#### Scenario: Corrupt dictionary offsets are rejected
- **WHEN** a derived negative fixture corrupts a dictionary offset or index value
- **THEN** validation fails deterministically before any string view is published

### Requirement: Committed visibility intersection
The system SHALL apply checkpointed committed visibility — per-vector insertion and deletion version records — to each morsel before column decode, so deleted rows never surface and untracked vectors are fully visible. Transaction-local rows, update overlays, and visibility requiring WAL replay MUST remain deterministic placeholders for clean read-only files.

#### Scenario: Deleted rows never surface
- **WHEN** a fixture table has rows deleted and checkpointed
- **THEN** scans return exactly the surviving rows in a compacted ordered selection, matching native output

#### Scenario: Fully invisible morsel skips column decode
- **WHEN** a morsel's rows are all invisible under committed visibility
- **THEN** the scan emits no rows for it and the counters show no column pages read

#### Scenario: Transaction-local reads are placeholders
- **WHEN** a scan is asked for transaction-local rows or update overlays
- **THEN** it fails with the stable unsupported-feature diagnostic before any read

### Requirement: Selection and semi-mask intersection
The system SHALL accept pushed column predicates and an enabled semi mask on a scan, intersect them with committed visibility, and use chunked-group merged statistics (zone maps) to skip whole chunked groups before any page read. A range whose mask holds no masked offset MUST be skipped without column I/O, and predicate-driven scans MUST agree with native results.

#### Scenario: Zone-map skip avoids decoding
- **WHEN** a scan carries a pushed predicate proven false by a chunked group's merged statistics
- **THEN** the group's pages are not read and the skip is reported in the counters

#### Scenario: Semi-mask restricts output
- **WHEN** a scan runs with an enabled semi mask covering a subset of offsets
- **THEN** only masked rows are emitted and match native output for the same predicate set

#### Scenario: Empty mask range skips I/O
- **WHEN** a morsel range contains no masked offset
- **THEN** no column page is read for that range and the skip is counted

### Requirement: Decode accounting
The system SHALL account for every scan's I/O and copies — pages read and skipped with skip reason, chunked groups and segments skipped, bytes read, bytes decompressed, bytes copied with recorded copy reason, values decoded, morsels emitted, and rows dropped by visibility or selection — and expose the counters per scan and in inspection reports.

#### Scenario: Counters are stable and complete
- **WHEN** the same scan runs twice over the same fixture
- **THEN** both runs report identical counter values covering reads, skips, copies, and decoded values

#### Scenario: Copies are explained
- **WHEN** a scan copies bytes from native pages into execution buffers
- **THEN** each copy carries a recorded reason and is reflected in the copied-bytes counter

### Requirement: Validation before row publication
The system SHALL validate every morsel's derived facts — row counts, offset ranges, codec metadata, null lengths, dictionary offsets, and geometry — before publishing rows to a caller. Any failure MUST produce a deterministic diagnostic naming the table, column, group, and source page/offset, publish no partial rows, and leave no outstanding page leases.

#### Scenario: Corrupt metadata fails cleanly
- **WHEN** a derived negative fixture corrupts segment or dictionary metadata discovered mid-scan
- **THEN** the scan fails with a deterministic diagnostic and exposes no rows

#### Scenario: Failing scans release leases
- **WHEN** a scan fails at any point
- **THEN** scope leak checks report no outstanding page leases after the failure

### Requirement: Inspection reporting and native comparison
The system SHALL extend deterministic inspection reports with a node-scan section (delivered scope, per-table codecs, counters, support status) and SHALL validate node-column scans differentially against captured native oracle query results for the fixture databases, including nulls, deleted-row exclusion, projections, and string bytes.

#### Scenario: Inspector reports node-scan facts
- **WHEN** the inspector runs over a fixture database
- **THEN** the report states the node-scan scope, per-table codec usage, and support status deterministically

#### Scenario: Scans agree with the native oracle
- **WHEN** fixture scans are compared with captured oracle query output
- **THEN** projected values, nulls, deleted-row exclusion, and string bytes match exactly

### Requirement: Node-scan fixture provenance and coverage
The fixture manifest SHALL record the released Ladybug v0.21.1 oracle asset (URL and SHA-256), platform, generator command, per-fixture expected scan outputs, and hashes. Fixtures SHALL cover multiple chunked groups, multiple node groups, nulls under every required codec, strings crossing pages, checkpointed deleted rows, full and partial projections, zone-map skips, semi-mask scans, and corrupt-segment/dictionary negatives, and verification MUST fail when any required case is missing.

#### Scenario: Manifest is verified
- **WHEN** node-scan compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required fixture case is absent
- **THEN** fixture verification fails before the node-scan capability is advertised

### Requirement: Node-scan placeholders
Write columns, local-storage and transaction-local reads, checkpoint merging, update overlays, relationship/CSR column reads, index-content reads, nested list/array/struct columns, and codecs beyond the required set SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages or allocating durable state.

#### Scenario: Placeholder paths fail deterministically
- **WHEN** a caller invokes a placeholder scan path such as a CSR relationship read or a write-column read
- **THEN** the call fails with the stable diagnostic before any page read or allocation
