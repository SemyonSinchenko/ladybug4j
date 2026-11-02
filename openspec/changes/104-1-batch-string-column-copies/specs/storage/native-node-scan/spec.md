# Spec Delta

## MODIFIED Requirements

### Requirement: Dictionary strings copy bytes once
The system SHALL decode a dictionary string morsel by validating every referenced index, resolving each value's byte range from the dictionary offsets, sizing the UTF-8 buffer from those ranges with checked arithmetic, and copying each value's bytes from pinned pages exactly once. Dense referenced spans MUST validate their offset window as monotonic and in the data; sparse spans MUST validate each value's offset pair. Validation MUST precede any copy. The copy MUST pin each touched dictionary data page once per morsel and copy every resolved range in that page while it is pinned; page pins, segment lookups, and scan metrics MUST NOT be taken or recorded per value.

#### Scenario: String bytes are copied once
- **WHEN** a fixture string column is scanned
- **THEN** the copied-bytes counter for dictionary data equals the total byte length of the emitted non-null values

#### Scenario: Strings crossing pages stay intact
- **WHEN** referenced dictionary data spans page boundaries
- **THEN** every value's bytes equal the native oracle's output byte for byte

#### Scenario: Scattered references decode only their own offsets
- **WHEN** a morsel references a few values spread across a large dictionary
- **THEN** the emitted values are correct and the morsel decodes only the bit-packing groups that hold those values' offset pairs, not the offset window spanning them

#### Scenario: One pin per touched data page
- **WHEN** a morsel of many short strings whose bytes lie in a few dictionary data pages is scanned
- **THEN** the page-pin count of the morsel equals the number of distinct data pages its values touch
