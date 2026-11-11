# Spec Delta

## MODIFIED Requirements

### Requirement: Required codec decoding
The system SHALL decode the version-49 compression codecs — uncompressed, constant, integer bit-packing, boolean bit-packing, and ALP — reproducing native values exactly, and decode null side-chunks into inverted-validity masks. Bit-packing layout (per-32-value chunks, in-stream bit widths, frame-of-reference offsets), values-per-page, and zero-page constant segments MUST follow the pinned source, and a codec code outside the required set MUST fail deterministically.

#### Scenario: Each required codec decodes correctly
- **WHEN** fixtures containing uncompressed, constant, integer bit-packed, boolean bit-packed, and ALP segments are scanned
- **THEN** decoded values equal the native oracle's results for every segment

#### Scenario: Unsupported codec is rejected
- **WHEN** a segment declares a compression code outside the required set
- **THEN** the scan fails with a deterministic diagnostic naming the codec and source location

#### Scenario: Corrupt packed payload is rejected
- **WHEN** a derived negative fixture corrupts packed bytes or a frame-of-reference header
- **THEN** decoding fails deterministically instead of producing values

## ADDED Requirements

### Requirement: Floating values decode bit-exactly
`FLOAT` and `DOUBLE` columns SHALL decode to the exact IEEE 754 bit patterns native stores, from uncompressed, constant and ALP segments, including NaN payloads, both signed zeros, infinities and subnormals. A constant floating segment SHALL take its value from the segment's minimum, narrowed to `FLOAT` for a `FLOAT` column as native does.

#### Scenario: Special values survive decoding
- **WHEN** fixture `FLOAT` and `DOUBLE` columns holding NaN, -0.0, 0.0, +inf, -inf, the smallest subnormal and the largest finite value, with nulls, are scanned
- **THEN** every decoded bit pattern and null marker equals the native oracle's value

#### Scenario: Constant floating segments
- **WHEN** a fixture segment holding one repeated `FLOAT` value and one repeated `DOUBLE` value is scanned
- **THEN** native stored it as a constant segment, and every decoded value equals the stored value bit for bit

### Requirement: ALP segment decoding
An ALP segment SHALL decode as native `v0.22.1` does: the child segment's integers, unpacked by its constant or integer bit-packing metadata, are multiplied by native's factor table entry with 64-bit wrap-around, converted to the column's floating type and multiplied by native's inverse-exponent table entry in that type's arithmetic; then every exception record replaces the value at its position. The exponent, factor, exception count and capacity SHALL come from the segment metadata.

#### Scenario: Values and exceptions follow native
- **WHEN** fixture ALP segments of both floating types are scanned, with exceptions for NaN, infinities, -0.0 and values that do not round-trip
- **THEN** every decoded bit pattern and null marker equals the native oracle's result

#### Scenario: Exceptions on several pages
- **WHEN** an ALP segment's exception records fill more than one page
- **THEN** records are read whole from each page, never across a page boundary, and every patched value equals native's

#### Scenario: Constant child
- **WHEN** an ALP segment's child segment is constant, because every encodable value is equal and the others are exceptions
- **THEN** the data pages are located from native's page count for that child, and every decoded value equals native's

### Requirement: ALP metadata is validated before reading pages
An ALP segment SHALL be rejected with a deterministic diagnostic before any page read when its exponent or factor is outside native's tables for its floating type, its exception count exceeds its capacity, its exception pages do not fit its page count, its child is neither constant nor integer bit-packed, or its column is not `FLOAT` or `DOUBLE`. Exception positions SHALL be strictly increasing and below the value count, or decoding SHALL fail.

#### Scenario: Corrupt ALP metadata
- **WHEN** derived negative fixtures set an exponent above native's maximum, an exception count above the capacity, a child codec of `ALP`, and an ALP segment in an `INT64` column
- **THEN** each scan fails with the deterministic diagnostic naming the field, and no page is read

#### Scenario: Corrupt exception records
- **WHEN** a derived negative fixture gives two exception records the same position, or a position beyond the value count
- **THEN** decoding fails deterministically instead of producing values

### Requirement: Floating codec fixture coverage
The node-scan fixtures SHALL contain `FLOAT` and `DOUBLE` segments written by native `v0.22.1` in every form native chooses for them, and the manifest SHALL record for each segment its codec and, for ALP, its exponent, factor, exception count, exception capacity and child codec, as read from the native metadata.

#### Scenario: Floating fixture coverage is verified
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if either floating type lacks an uncompressed segment, a constant segment, an ALP segment with a bit-packed child, an ALP segment with a constant child, an ALP segment without exceptions, an ALP segment whose exceptions span more than one page, or nulls in an ALP segment
