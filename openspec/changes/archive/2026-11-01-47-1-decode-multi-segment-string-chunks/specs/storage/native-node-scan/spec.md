# Spec Delta

## ADDED Requirements

### Requirement: Multi-segment string chunks decode
The system SHALL decode a string column chunk that native `v0.22.1` stores as several segments. Each segment carries its own index, dictionary-offset, and dictionary-data sub-chunks, and its index values SHALL resolve only in that segment's own dictionary. A morsel or selection that spans a segment boundary SHALL decode every value as native does, with nulls preserved.

#### Scenario: Multi-segment string column is byte-exact
- **WHEN** the multi-segment string fixture's string column is fully scanned
- **THEN** row count, null count, and the byte checksum of all values equal the manifest's native facts, and every captured row equals the native output byte for byte

#### Scenario: Morsel crosses a segment boundary
- **WHEN** a morsel's rows start in one string segment and end in the next
- **THEN** every value equals the native output, and no value is resolved through the other segment's dictionary

#### Scenario: Selection spans segments
- **WHEN** a selection or semi mask keeps scattered rows on both sides of a string segment boundary
- **THEN** exactly the selected rows are emitted, each equal to the native output

#### Scenario: Bytes are still copied once
- **WHEN** a multi-segment string column is scanned
- **THEN** the copied-bytes counter for dictionary data equals the total byte length of the emitted non-null values

### Requirement: Multi-segment string chunks validate before decode
Every segment of a string column chunk SHALL pass the dictionary checks a single-segment chunk passes. A segment without a dictionary, or whose index sub-chunk declares a value count other than the segment's own, SHALL fail at column open. Index and offset checks for every segment a morsel touches SHALL complete before any byte of that morsel is copied.

#### Scenario: Segment without a dictionary is rejected
- **WHEN** a string column chunk has a segment that carries no dictionary sub-chunks
- **THEN** column open fails with a deterministic invalid-format diagnostic naming the table, column, and segment, before any page is read

#### Scenario: Index count disagrees with its segment
- **WHEN** a segment's index sub-chunk declares a value count different from the segment's value count
- **THEN** column open fails with a deterministic invalid-format diagnostic naming the table, column, and segment

#### Scenario: Corrupt later segment publishes nothing
- **WHEN** a derived negative fixture corrupts a dictionary offset or index value in a string segment other than the first, and a morsel spans into that segment
- **THEN** the scan fails with a deterministic diagnostic naming that segment's dictionary, exposes no rows of the morsel, and leaves no outstanding page leases

## MODIFIED Requirements

### Requirement: Node-scan fixture provenance and coverage
The fixture manifest SHALL record the released Ladybug v0.22.1 oracle asset (URL and SHA-256), platform, generator command, per-fixture expected scan outputs, and hashes. Fixtures SHALL cover multiple chunked groups, multiple node groups, nulls under every required codec, strings crossing pages, multi-segment string chunks, checkpointed deleted rows, full and partial projections, zone-map skips, semi-mask scans, and corrupt-segment/dictionary negatives, and verification MUST fail when any required case is missing.

#### Scenario: Manifest is verified
- **WHEN** node-scan compatibility tests run
- **THEN** every consumed fixture has a manifest entry with provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required fixture case is absent
- **THEN** fixture verification fails before the node-scan capability is advertised

#### Scenario: Multi-segment string fixture records its native facts
- **WHEN** the multi-segment string fixture is verified
- **THEN** its manifest records the build recipe, the per-segment value counts and segment boundaries of the string column as written by native `v0.22.1`, and the expected aggregate facts, and the verification checks that the column has more than one segment
