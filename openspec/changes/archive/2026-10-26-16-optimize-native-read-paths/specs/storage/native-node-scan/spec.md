# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned node-column read scope
The system SHALL read node-table columns only from a validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.21.1 storage-version-47 database file with no pending WAL or shadow artifacts, treating the file as read-only bytes. Pending artifacts MUST be refused at database open and at read-snapshot acquisition, before any scan of that snapshot starts; scans MUST NOT mutate, truncate, or repair the file, and file hashes MUST be unchanged after any scan.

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

### Requirement: Projected morsel scans
The system SHALL expose per-table scans that take a column projection and emit ordered batches of at most 2,048 rows honoring chunked-group boundaries, producing the internal-ID column from the table ID and decoded offsets without reading any page for it. Unprojected columns MUST NOT be decoded, observable through decode counters. The internal-ID column MUST be written as table-ID and offset struct-of-arrays buffers without creating a Java object per row.

#### Scenario: Full projection matches native output
- **WHEN** all benchmark columns of a fixture node table are scanned
- **THEN** emitted values, including nulls, equal the native oracle's read of the same table

#### Scenario: Partial projection skips column decode
- **WHEN** a scan projects one column of a multi-column table
- **THEN** the decode counters show zero pages and zero values read for unprojected columns

#### Scenario: Internal-ID column is synthesized
- **WHEN** a scan includes the internal-ID column
- **THEN** IDs are dense `(table ID, offset)` pairs derived from group geometry without page reads

#### Scenario: Internal-ID column allocates no per-row objects
- **WHEN** steady-state batches including the internal-ID column are measured
- **THEN** per-batch heap allocation does not grow with the batch's row count

## ADDED Requirements

### Requirement: Direct decode into vector memory
The system SHALL decode each page range of a fixed-width or boolean column directly into the output vector's data buffer through a validated batch write view, without staging values in an intermediate per-value buffer. Plain values MUST use little-endian bulk loads and bit-packed values MUST be unpacked word at a time.

#### Scenario: Codec output equals the reference decoder
- **WHEN** fixtures covering uncompressed, constant, integer bit-packed (every bit width present in the fixtures, including signed and frame-of-reference cases), and boolean bit-packed segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unaligned and tail ranges decode correctly
- **WHEN** a morsel starts or ends inside a 32-value bit-packing chunk or mid-page
- **THEN** decoded values equal the native oracle's results with no value read from outside the segment

#### Scenario: No intermediate value copy is counted
- **WHEN** a fixed-width column of a fixture is scanned
- **THEN** the copy counters record no staging copy between page bytes and the output data buffer

### Requirement: Null columns decode into validity bitmaps
The system SHALL decode a column's null side-chunk directly into the output vector's Arrow-polarity validity bitmap, inverting Ladybug null bits once per word and zeroing unused tail bits. It MUST NOT expand null markers to one value per row, and MUST set the output's may-have-nulls state from the decoded words.

#### Scenario: Validity equals native nulls
- **WHEN** fixture columns with nulls under every required codec are scanned
- **THEN** every output validity bit equals the negation of the native null marker

#### Scenario: Null-free morsel reports no nulls
- **WHEN** a morsel's null side-chunk is constant non-null or decodes to all-valid words
- **THEN** the output vector reports it may not have nulls and every validity bit in the morsel is set

#### Scenario: Validity tail bits are zero
- **WHEN** a morsel's row count is not a multiple of 64
- **THEN** the validity bits past the row count are zero

### Requirement: Dictionary strings copy bytes once
The system SHALL decode a dictionary string morsel by validating every referenced index, resolving each value's byte range from the dictionary offsets, sizing the UTF-8 buffer from those ranges with checked arithmetic, and copying each value's bytes from pinned pages exactly once. Dense referenced spans MUST validate their offset window as monotonic and in the data; sparse spans MUST validate each value's offset pair. Validation MUST precede any copy.

#### Scenario: String bytes are copied once
- **WHEN** a fixture string column is scanned
- **THEN** the copied-bytes counter for dictionary data equals the total byte length of the emitted non-null values

#### Scenario: Strings crossing pages stay intact
- **WHEN** referenced dictionary data spans page boundaries
- **THEN** every value's bytes equal the native oracle's output byte for byte

#### Scenario: Scattered references decode only their own offsets
- **WHEN** a morsel references a few values spread across a large dictionary
- **THEN** the emitted values are correct and the morsel decodes only those values' offset pairs, not the offset window spanning them

### Requirement: Dictionary data bodies are uncompressed
The system SHALL accept a dictionary data body only when it is stored uncompressed, as native writes it, and MUST reject any other declared codec at column open.

#### Scenario: Compressed dictionary data is rejected
- **WHEN** a dictionary data body declares a codec other than uncompressed
- **THEN** column open fails with a deterministic diagnostic naming the sub-chunk before any page is read

### Requirement: Copies are counted by reason
Every byte copy that remains between native page bytes and execution buffers SHALL be recorded in the scan's copy counters under a stable copy reason. A copy MUST NOT occur without being counted.

#### Scenario: Copy counters reconcile
- **WHEN** a fixture scan completes
- **THEN** the sum of copied bytes by reason equals the bytes written into output buffers from page memory, as recomputed by the test from the emitted batches

### Requirement: Node-scan steady-state allocation budget
A steady-state node-column scan over pooled output chunks SHALL allocate no Java object per row and no heap array per batch. Its per-batch heap allocation MUST stay within the stage-15 per-borrow shell budget plus a documented constant for scan state, and MUST NOT grow with the batch's row count. Page-access frames MUST NOT be allocated per batch once the frame budget is warm.

#### Scenario: Fixed-width and string scans meet the budget
- **WHEN** an allocation-budget test scans steady-state batches of fixed-width, null-bearing, and dictionary string columns
- **THEN** per-batch allocated bytes stay within the documented budget and are equal within tolerance for small and full batches

#### Scenario: No native allocation per batch
- **WHEN** a warm scan emits steady-state batches
- **THEN** memory metrics show no native allocation and no arena creation per batch

#### Scenario: Masked scans meet the budget
- **WHEN** an allocation-budget test scans steady-state batches through an enabled semi mask
- **THEN** per-batch allocated bytes stay within the same documented budget and do not grow with the masked row count

### Requirement: Mid-scale node-scan fixture
The fixture corpus SHALL include one LDBC-shaped mid-scale database generated by the pinned native release, spanning multiple node groups with dictionary-heavy string columns and null-bearing columns. Its manifest MUST record oracle provenance, generator command, expected aggregate facts, and hashes, and node-scan tests MUST verify those facts.

#### Scenario: Mid-scale scan matches expected facts
- **WHEN** every node table of the mid-scale fixture is fully scanned
- **THEN** row counts, null counts, and value checksums equal the manifest's recorded native facts
