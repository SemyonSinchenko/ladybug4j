# Spec Delta

## MODIFIED Requirements

### Requirement: Zero-copy Arrow, FFM, and vector boundary
For supported fixed-width vectors, Arrow views, bounded FFM views, Vector API operations, and generated-stage-shaped access SHALL observe the same physical data and validity buffers. Crossing these boundaries MUST NOT copy data solely for interoperation or create a field vector per expression or operator, except for the counted client-export conversions that main/arrow-export names.

#### Scenario: Fixed-width round trip
- **WHEN** an Arrow-owned nullable fixed-width vector is viewed through FFM, modified with the Vector API, passed through a generated-stage-shaped boundary, and exposed again as Arrow
- **THEN** every boundary observes identical buffer addresses and values and the interop-copy counter remains zero

#### Scenario: Tail and sliced round trip
- **WHEN** the round trip processes a sliced vector with nulls and a final partial SIMD width
- **THEN** loads and stores remain in bounds, values and validity match scalar access, and no boundary copy occurs

#### Scenario: Interval export conversion is the named exception
- **WHEN** an INTERVAL column crosses the client Arrow export
- **THEN** its values are converted under the interval copy reason of main/arrow-export, and internal Arrow, FFM and generated-stage access to the vector still observes the same 16 bytes per value

## ADDED Requirements

### Requirement: Interval values are 16 native bytes
An INTERVAL vector SHALL store each value in the native 16-byte layout, little-endian: `months` (signed 32-bit) at offset 0, `days` (signed 32-bit) at offset 4, and `micros` (signed 64-bit) at offset 8. Execution SHALL read a value as two 64-bit words, the first holding `months` in its low half and `days` in its high half, the second holding `micros`. Every bit pattern SHALL be a valid value.

#### Scenario: Word layout
- **WHEN** the value 1 month, -2 days, 3 microseconds is written to a vector
- **THEN** the 16 bytes are `01 00 00 00`, `FE FF FF FF`, `03 00 00 00 00 00 00 00`, and the first word read back is `0xFFFFFFFE00000001`

#### Scenario: Extreme fields are values
- **WHEN** each field holds its minimum and its maximum, next to a null
- **THEN** each value reads back equal, and only the null position is invalid
