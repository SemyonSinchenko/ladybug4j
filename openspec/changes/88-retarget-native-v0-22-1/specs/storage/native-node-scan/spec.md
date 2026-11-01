# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned node-column read scope
The system SHALL read node-table columns only from a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database file with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any scan of that snapshot starts; scans MUST NOT mutate, truncate, or repair the file, and file hashes MUST be unchanged after any scan.

#### Scenario: Fixture node table scans
- **WHEN** a projected scan opens a validated fixture database's node table
- **THEN** it produces ordered morsels of decoded values with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block scans
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database at open or at read-snapshot acquisition
- **THEN** the open or snapshot acquisition refuses without mutation, consistent with the W0 open-refusal contract, and no scan of that snapshot starts

#### Scenario: Scans perform no per-call artifact checks
- **WHEN** a scan opens and emits morsels inside an acquired read snapshot
- **THEN** no file-system existence check for pending artifacts runs during scan open or per morsel

#### Scenario: Scans leave the file unchanged
- **WHEN** any scan, including a failing one, completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Required codec decoding
The system SHALL decode the version-49 compression codecs of the baseline tranche — uncompressed, constant, integer bit-packing, and boolean bit-packing — reproducing native values exactly, and decode null side-chunks into inverted-validity masks. Bit-packing layout (per-32-value chunks, in-stream bit widths, frame-of-reference offsets), values-per-page, and zero-page constant segments MUST follow the pinned source, and a codec code outside the required set MUST fail deterministically.

#### Scenario: Each required codec decodes correctly
- **WHEN** fixtures containing uncompressed, constant, integer bit-packed, and boolean bit-packed segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unsupported codec is rejected
- **WHEN** a segment declares a compression code outside the required set
- **THEN** the scan fails with a deterministic diagnostic naming the codec and source location

#### Scenario: Corrupt packed payload is rejected
- **WHEN** a derived negative fixture corrupts packed bytes or a frame-of-reference header
- **THEN** decoding fails deterministically instead of producing values

### Requirement: Node-scan fixture provenance and coverage
The fixture manifest SHALL record the released Ladybug v0.22.1 oracle asset (URL and SHA-256), platform, generator command, per-fixture expected scan outputs, and hashes. Fixtures SHALL cover multiple chunked groups, multiple node groups, nulls under every required codec, strings crossing pages, checkpointed deleted rows, full and partial projections, zone-map skips, semi-mask scans, and corrupt-segment/dictionary negatives, and verification MUST fail when any required case is missing.

#### Scenario: Manifest is verified
- **WHEN** node-scan compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required fixture case is absent
- **THEN** fixture verification fails before the node-scan capability is advertised

### Requirement: Nested column chunk geometry
The system SHALL validate the storage metadata of `LIST`, `ARRAY`, and `STRUCT` column chunks, `MAP` and `UNION` included, at open, as native `v0.22.1` writes them. A nested parent chunk SHALL occupy no value pages and keep its own null chunk. Every child chunk SHALL pass the same codec, page-range, and null checks as a top-level chunk, recursively, before any page is decoded.

#### Scenario: Native nested columns open
- **WHEN** the parameterized-type fixture written by native `v0.22.1` is opened
- **THEN** every nested column, including the doubly nested `STRUCT(a INT64[])[]`, passes validation and the node table opens

#### Scenario: Nested parent with value pages
- **WHEN** a nested parent chunk declares a page range, or a child chunk's page range leaves the file
- **THEN** open fails with a deterministic invalid-format diagnostic naming the table, group, column, and child path, and no page is decoded
