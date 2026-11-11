# Spec Delta

## MODIFIED Requirements

### Requirement: Fixed-width value decoding
The system SHALL decode the fixed-width integer column types `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `SERIAL`, `INT128` and `UINT128`, `DECIMAL(p, s)` of every valid precision and scale, and `DATE` — plus any other fixed-width physical type whose value body the shared serialized-type vocabulary already supports — into the stage-05 execution layout with little-endian bytes and Arrow-polarity validity, and MUST refuse a column whose logical/physical pairing has no decodable value body. A `SERIAL` column SHALL decode as stored `INT64` values; its values are never derived from row offsets. A `DECIMAL` column SHALL decode as the scaled integers of its physical type.

#### Scenario: Values match native output
- **WHEN** fixture `INT64` and `DATE` columns are scanned with nulls present
- **THEN** every decoded value and null marker equals the native oracle's query result

#### Scenario: Integer widths match native output
- **WHEN** fixture columns of every integer width and of `SERIAL` are scanned with nulls, the type's minimum and maximum, and zero present
- **THEN** every decoded value and null marker equals the native oracle's query result, unsigned values are zero-extended and signed values sign-extended

#### Scenario: Exact numerics match native output
- **WHEN** fixture `INT128`, `UINT128` and `DECIMAL` columns of precisions 4, 9, 18 and 38 are scanned with nulls, the type's minimum and maximum, zero and negative values present
- **THEN** every decoded value and null marker equals the native oracle's result, a decimal's stored integer equals native's scaled value, and its decimal text equals native's

#### Scenario: SERIAL is a stored column
- **WHEN** a fixture node table with a `SERIAL` primary key, created by native with rows inserted, deleted and checkpointed, is scanned
- **THEN** the decoded `SERIAL` values equal native's stored values, including gaps left by the deleted rows

#### Scenario: Undecodable pairing is refused
- **WHEN** a fixture column carries a logical type whose value body is unsupported
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

## ADDED Requirements

### Requirement: INT128 bit-packing decodes as native
An `INT128` bit-packed segment, including one of an `INT128`-backed `DECIMAL`, SHALL decode as native `v0.22.1`'s 128-bit packer does: 32-value chunks read as little-endian 32-bit words, sign extension from the packed width when values may be negative, and the frame-of-reference offset added with 128-bit wrap-around. Width, sign flag and offset SHALL be derived from the 16-byte minimum and maximum as native does.

#### Scenario: Packed widths and offsets
- **WHEN** fixture `INT128` segments that native packed with widths below 64, between 64 and 127, with a frame of reference over positive values, over all-negative values (which native packs like mixed signs, without an offset), and with mixed signs are scanned
- **THEN** every decoded value equals the native oracle's result, including values whose high word is non-zero

#### Scenario: Partial last chunk
- **WHEN** an `INT128` bit-packed segment whose value count is not a multiple of 32 is scanned from an offset inside its last chunk
- **THEN** only the in-range values are decoded, and they equal native's

#### Scenario: Full width falls back to uncompressed
- **WHEN** a fixture `INT128` chunk holds `-2^127`, or values whose range needs 128 bits
- **THEN** native stored it uncompressed, and every decoded value equals native's

### Requirement: 16-byte constant segments
A constant segment of an `INT128` column, or of an `INT128`-backed `DECIMAL` column, SHALL take its value from all 16 bytes of the segment's minimum. A constant segment of a narrower `DECIMAL` SHALL take its value as its physical integer type does.

#### Scenario: Constant wide value
- **WHEN** a fixture segment holding one repeated `INT128` value whose high word is non-zero, and one holding a repeated `DECIMAL(38, 10)` value, is scanned
- **THEN** native stored each as a constant segment, and every decoded value equals the stored value

### Requirement: UINT128 segments are uncompressed
A `UINT128` column SHALL decode from uncompressed segments only, as native `v0.22.1` writes them. A `UINT128` segment declaring any other codec SHALL be rejected before any page read, and its column statistics, which native fills with placeholders, SHALL never be used to prune or decode values.

#### Scenario: Uncompressed UINT128
- **WHEN** a fixture `UINT128` column holding 0, `2^64`, `2^128 − 1`, a repeated value and nulls is scanned
- **THEN** every segment is uncompressed, and every decoded value and null marker equals the native oracle's result

#### Scenario: Other codec rejected
- **WHEN** a derived negative fixture declares integer bit-packing or constant compression for a `UINT128` segment
- **THEN** opening the scan fails with the deterministic unsupported-codec diagnostic naming the codec and the column, and no page is read

### Requirement: Exact numeric fixture coverage
The node-scan fixtures SHALL contain `INT128`, `UINT128` and `DECIMAL` segments written by native `v0.22.1` in every form native chooses for them, and the manifest SHALL record for each segment its codec and, for bit-packing, its width, sign flag and offset, as derived from the native metadata.

#### Scenario: Exact numeric fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if `INT128` lacks an uncompressed segment, a constant segment, a bit-packed segment with a width above 64, a bit-packed segment with a frame of reference, or nulls in a bit-packed segment; if `UINT128` lacks an uncompressed segment with nulls; or if any of the four decimal physical widths lacks a bit-packed segment with negative values and a constant segment
