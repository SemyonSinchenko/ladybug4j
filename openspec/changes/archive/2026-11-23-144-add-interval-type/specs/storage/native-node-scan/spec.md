# Spec Delta

## MODIFIED Requirements

### Requirement: Fixed-width value decoding
The system SHALL decode the fixed-width integer column types `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128` and `UINT128`, `DECIMAL(p, s)` of every valid precision and scale, `DATE`, and `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ`, and `INTERVAL` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body. A `SERIAL` column SHALL decode as stored `INT64` values; its values are never derived from row offsets. A `DECIMAL` column SHALL decode as the scaled integers of its physical type. A timestamp column SHALL decode as the stored `INT64` values in its type's unit. An `INTERVAL` column SHALL decode as its stored 16-byte values, every spelling preserved.

#### Scenario: Values match native output
- **WHEN** fixture `INT64` and `DATE` columns are scanned with nulls present
- **THEN** every decoded value and null marker equals the native oracle's query result

#### Scenario: Integer widths match native output
- **WHEN** fixture columns of every integer width and of `SERIAL` are scanned with nulls, the type's minimum and maximum, and zero present
- **THEN** every decoded value and null marker equals the native oracle's query result, unsigned values are zero-extended and signed values sign-extended

#### Scenario: Exact numerics match native output
- **WHEN** fixture `INT128`, `UINT128` and `DECIMAL` columns of precisions 4, 9, 18 and 38 are scanned with nulls, the type's minimum and maximum, zero and negative values present
- **THEN** every decoded value and null marker equals the native oracle's result, a decimal's stored integer equals native's scaled value, and its decimal text equals native's

#### Scenario: Timestamps match native output
- **WHEN** fixture columns of each timestamp type are scanned with nulls, values before the epoch, and values near the `INT64` limits of the type's unit present
- **THEN** every decoded value equals native's raw value, every null marker equals native's, and the value text of every decoded value equals native's

#### Scenario: SERIAL is a stored column
- **WHEN** a fixture node table with a `SERIAL` primary key, created by native with rows inserted, deleted and checkpointed, is scanned
- **THEN** the decoded `SERIAL` values equal native's stored values, including gaps left by the deleted rows

#### Scenario: Undecodable pairing is refused
- **WHEN** a fixture column carries a logical type whose value body is unsupported
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

#### Scenario: Intervals match native output
- **WHEN** the interval fixture column, with nulls, negative fields and each field's extremes, is scanned
- **THEN** each value equals the months, days and micros captured from native `v0.22.1`, and `1 month` and `30 days` stay distinct stored values

### Requirement: Dictionary data bodies are uncompressed
The system SHALL accept a dictionary data body only when it is stored uncompressed, as native writes it for a non-empty body, or as a `CONSTANT` segment with zero values and zero pages, as native writes it for an empty dictionary, and MUST reject any other declared codec at column open.

#### Scenario: Compressed dictionary data is rejected
- **WHEN** a dictionary data body declares a codec other than uncompressed
- **THEN** column open fails with a deterministic diagnostic naming the sub-chunk before any page is read

#### Scenario: Empty dictionary data body
- **WHEN** a string column chunk has an empty dictionary whose data body is `CONSTANT` with zero values and zero pages
- **THEN** column open succeeds and the chunk's nulls and empty values scan correctly

#### Scenario: Constant dictionary data with values is rejected
- **WHEN** a dictionary data body declares `CONSTANT` with one or more values or pages
- **THEN** column open fails with a deterministic diagnostic naming the sub-chunk before any page is read

## ADDED Requirements

### Requirement: Interval columns are uncompressed
A value-bearing `INTERVAL` segment SHALL decode only with the `UNCOMPRESSED` codec and a 16-byte width. A `CONSTANT` segment with zero values and zero pages, which native `v0.22.1` writes for an empty nested child chunk, SHALL be accepted and expose no values. Any other codec or width, a `CONSTANT` segment with values, or a page range outside the column SHALL fail deterministically before values are exposed.

#### Scenario: Fixture confirms the codec
- **WHEN** the manifest of the interval fixture is read
- **THEN** every value-bearing `INTERVAL` segment records `UNCOMPRESSED` with a width of 16 bytes

#### Scenario: Empty nested child chunk
- **WHEN** a native fixture has a chunk whose `INTERVAL[]`, `INTERVAL[n]` and `MAP(STRING, INTERVAL)` values are all null or empty, so their INTERVAL child is `CONSTANT` with zero values and zero pages
- **THEN** the scan succeeds and returns those nulls and empty values

#### Scenario: A constant segment with values is refused
- **WHEN** a mutated copy of the fixture declares `CONSTANT` for an `INTERVAL` segment that holds values
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic, and no value is exposed

#### Scenario: Another codec is refused
- **WHEN** a mutated copy of the fixture declares a bit-packing codec for an `INTERVAL` segment
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic, and no value is exposed

### Requirement: Interval statistics are never read
A scan SHALL NOT use the stored minimum or maximum of an `INTERVAL` column chunk, because native `v0.22.1` stores placeholder statistics for it. No `INTERVAL` predicate SHALL skip a chunk or a row group.

#### Scenario: No zone-map skip
- **WHEN** a filter on an `INTERVAL` property is run over chunks whose stored statistics are the placeholders 0 and `UINT64_MAX`
- **THEN** no chunk is skipped by that filter, the rows equal those of an unfiltered scan with the filter applied above it, and the scan counters record no zone-map skip
