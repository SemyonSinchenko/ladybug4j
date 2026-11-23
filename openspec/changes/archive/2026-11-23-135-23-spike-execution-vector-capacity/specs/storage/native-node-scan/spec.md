## MODIFIED Requirements

### Requirement: Projected morsel scans
The system SHALL expose per-table scans that take a column projection and emit ordered batches of at most the execution vector capacity (2,048 by default) rows honoring chunked-group boundaries, producing the internal-ID column from the table ID and decoded offsets without reading any page for it. Unprojected columns MUST NOT be decoded, observable through decode counters. The internal-ID column MUST be written as table-ID and offset struct-of-arrays buffers without creating a Java object per row.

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
