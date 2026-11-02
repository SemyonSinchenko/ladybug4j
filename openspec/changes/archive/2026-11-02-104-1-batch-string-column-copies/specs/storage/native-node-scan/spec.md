# Spec Delta

## ADDED Requirements

### Requirement: Dictionary string copies pin per page run
The system SHALL copy a dictionary string morsel's bytes one page run at a time. A page run is a maximal sequence of consecutive non-null values, in output order, whose bytes lie in the same dictionary data page. Each page run SHALL take one page pin, and its scan counters SHALL be recorded once. Page pins, page lookups, and scan-counter updates MUST NOT happen once per value.

#### Scenario: One pin per touched data page
- **WHEN** a morsel of many short strings is scanned, its values appear in dictionary order, and their bytes lie in a few dictionary data pages
- **THEN** the morsel's page pins on dictionary data equal the number of distinct data pages its values touch, and every value equals the expected string

#### Scenario: A value crossing a page boundary splits its run
- **WHEN** a morsel's values in dictionary order include one whose bytes cross a data page boundary
- **THEN** the morsel pins each touched data page once, and the crossing value's bytes equal the expected string byte for byte

#### Scenario: Batched counters keep their totals
- **WHEN** a fixture string column is scanned
- **THEN** the copied-bytes counter equals the total byte length of the emitted non-null values, and two identical runs report identical counters

### Requirement: Scattered dictionary offsets decode per page run
The system SHALL read the offset pairs of a sparse dictionary span by page run: consecutive offset positions, in output order, that lie in the same dictionary-offset page SHALL share one page pin and one decode call. The span SHALL still decode only its own values' offset pairs. Page pins and scan-counter updates MUST NOT happen once per value.

#### Scenario: Scattered offsets in one page take one pin
- **WHEN** a morsel references many scattered values whose offsets all lie in one dictionary-offset page
- **THEN** the morsel pins that offset page once, decodes exactly two offsets per non-null value (one for the last dictionary entry), and every value equals the expected string

#### Scenario: Offset pair crossing an offset page
- **WHEN** a sparse morsel references a value whose start offset is the last entry of one offset page and whose end offset is the first entry of the next
- **THEN** the scan succeeds, the value equals the expected string, and no page pin is left outstanding after the batch

#### Scenario: Corrupt scattered offset publishes nothing
- **WHEN** a derived negative fixture makes one scattered offset pair leave the data buffer or decrease
- **THEN** the scan fails with a deterministic diagnostic naming the dictionary before any byte of the morsel is copied, and leaves no outstanding page pins
