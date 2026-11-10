# Spec Delta

## MODIFIED Requirements

### Requirement: Fixed-width value decoding
The system SHALL decode the fixed-width integer column types `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8` and `SERIAL`, and `DATE` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body. A `SERIAL` column SHALL decode as stored `INT64` values; its values are never derived from row offsets.

#### Scenario: Values match native output
- **WHEN** fixture `INT64` and `DATE` columns are scanned with nulls present
- **THEN** every decoded value and null marker equals the native oracle's query result

#### Scenario: Integer widths match native output
- **WHEN** fixture columns of every integer width and of `SERIAL` are scanned with nulls, the type's minimum and maximum, and zero present
- **THEN** every decoded value and null marker equals the native oracle's query result, unsigned values are zero-extended and signed values sign-extended

#### Scenario: SERIAL is a stored column
- **WHEN** a fixture node table with a `SERIAL` primary key, created by native with rows inserted, deleted and checkpointed, is scanned
- **THEN** the decoded `SERIAL` values equal native's stored values, including gaps left by the deleted rows

#### Scenario: Undecodable pairing is refused
- **WHEN** a fixture column carries a logical type whose value body is unsupported
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

## ADDED Requirements

### Requirement: Integer-width codec coverage
Integer bit-packing SHALL decode every integer width with native frame-of-reference and sign rules, as native `getPackingInfo` computes them. A chunk whose bit width reaches the full value width SHALL be stored and decoded uncompressed, and a chunk whose minimum equals its maximum SHALL be constant.

#### Scenario: Offset and sign rules follow native
- **WHEN** a bit-packed integer chunk holds a positive range
- **THEN** its offset is the minimum
- **WHEN** a bit-packed signed chunk holds an all-negative or mixed-sign range
- **THEN** it has no offset and its values are sign-extended, because native's maximum-offset branch applies only when the minimum equals the maximum

#### Scenario: Every packing case per width
- **WHEN** fixture chunks of each integer width hold a positive range, an all-negative range (signed widths), a mixed-sign range (signed widths), a full-width range and a single repeated value, each with nulls
- **THEN** every decoded value equals the native oracle's result, and the manifest records each chunk's codec, bit width and offset as written by native

#### Scenario: Integer-width fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any integer width lacks a constant, a bit-packed and an uncompressed chunk with nulls, or if `SERIAL` lacks a constant and a bit-packed chunk
