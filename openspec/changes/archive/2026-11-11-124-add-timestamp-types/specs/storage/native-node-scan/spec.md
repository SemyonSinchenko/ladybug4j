# Spec Delta

## MODIFIED Requirements

### Requirement: Fixed-width value decoding
The system SHALL decode the fixed-width integer column types `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128` and `UINT128`, `DECIMAL(p, s)` of every valid precision and scale, `DATE`, and `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body. A `SERIAL` column SHALL decode as stored `INT64` values; its values are never derived from row offsets. A `DECIMAL` column SHALL decode as the scaled integers of its physical type. A timestamp column SHALL decode as the stored `INT64` values in its type's unit.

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

## ADDED Requirements

### Requirement: Timestamp columns use the INT64 codecs
A column of any timestamp type SHALL decode with exactly the codecs, validation and zone-map statistics of an `INT64` column, because native `v0.22.1` chooses the codec by physical type. A timestamp chunked group SHALL be skipped by a pushed predicate against its raw `INT64` minimum and maximum, compared with a constant of the same timestamp type.

#### Scenario: Same segments as INT64
- **WHEN** a fixture timestamp column is opened
- **THEN** each segment's codec, bit width and frame of reference equal those the manifest records from native's metadata, and the decoded values equal those of the same segment read as `INT64`

#### Scenario: Timestamp window skip
- **WHEN** a scan with the pushed predicate `ts >= timestamp('2030-01-01')` reads a fixture column whose chunked groups all end before 2030
- **THEN** no page of that column is read, and the scan produces no row

### Requirement: Timestamp fixture coverage
The node-scan fixtures SHALL contain columns of all five timestamp types written by native `v0.22.1`, and the manifest SHALL record for each segment its codec and, for bit-packing, its width and offset, and for each value its raw `INT64` value and native's value text.

#### Scenario: Timestamp fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any timestamp type lacks a bit-packed segment with a frame of reference, a constant segment, nulls in a bit-packed segment, or a value before the epoch; if `TIMESTAMP` lacks an uncompressed segment; or if no chunked group can be skipped by a timestamp window
