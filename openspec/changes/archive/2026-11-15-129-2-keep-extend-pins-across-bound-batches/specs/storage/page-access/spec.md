# Spec Delta

## MODIFIED Requirements

### Requirement: Page reuse within a scan window
The system SHALL serve every storage read of a node-column scan, CSR expansion, or degree/count helper through a page-access layer that reads each distinct file page at most once per scan window. A scan window is one morsel or expansion batch together with the column chunks it touches; a CSR expansion's window spans the consecutive bound batches of one scan that read one CSR node group, at most 64 of them, and ends at a node-group change, after the 64th batch, on any failure, and on close. Repeated access to a pinned page within the window MUST NOT issue another file read.

#### Scenario: Bit-packed null page is read once per window
- **WHEN** a node-column scan decodes several morsels whose null markers lie on the same bit-packed null page within one scan window
- **THEN** the page-read counter records that page once for the window

#### Scenario: Dictionary sub-chunks reuse pinned pages
- **WHEN** a dictionary string column decodes a morsel whose index, offset, and data values lie on already pinned pages
- **THEN** no additional file read is issued for those pages

#### Scenario: Values match the unoptimized reader
- **WHEN** every stage-07, stage-09, and stage-10 golden fixture is read through the page-access layer
- **THEN** decoded values, nulls, selections, packed slices, and degrees equal the recorded expected outputs unchanged

#### Scenario: Consecutive bound nodes reuse pinned pages
- **WHEN** a CSR expansion runs one bound batch per node for consecutive nodes of one CSR node group
- **THEN** pages the earlier batches pinned are hits for the later ones, and the scan pins each shared page once per window

#### Scenario: Expansion window ends with its bounds
- **WHEN** a bound batch leaves the window's CSR node group, the 64th batch of the window ends, a batch fails, or the scan closes
- **THEN** every page pin of the window has returned to the page cache
