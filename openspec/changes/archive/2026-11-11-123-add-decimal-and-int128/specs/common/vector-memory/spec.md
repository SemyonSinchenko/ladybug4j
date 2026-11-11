# Spec Delta

## ADDED Requirements

### Requirement: UINT128 execution layout
A `UINT128` vector SHALL store each value in 16 little-endian bytes, the low 64 bits first, both words unsigned, with an Arrow-polarity validity bitmap, byte-identical to native `uint128_t`. Reads and writes SHALL use the low and high 64-bit words and allocate no object per value.

#### Scenario: Boundary values round-trip
- **WHEN** `0`, `1`, `2^64`, `2^127` and `2^128 − 1` and a null are written to a `UINT128` vector and read back
- **THEN** each value's low and high words equal the written ones, and only the null position is invalid

#### Scenario: Native byte order
- **WHEN** the value `2^127 + 2` is written
- **THEN** its 16 bytes are `02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 80`

### Requirement: Decimal values are scaled integers
A `DECIMAL(p, s)` vector SHALL store each value as the integer `value · 10^s` in the layout of its physical type, `INT16`, `INT32`, `INT64` or `INT128` by precision, as native does. The precision and scale SHALL live only in the vector's logical type, never per value, and every stored integer SHALL satisfy `|v| < 10^p`.

#### Scenario: Scaled storage
- **WHEN** the `DECIMAL(4, 2)` values 12.34, -0.05 and a null are written
- **THEN** the `INT16` values are 1234 and -5, and only the null position is invalid

#### Scenario: Wide decimal
- **WHEN** the `DECIMAL(38, 10)` value -9999999999999999999999999999.9999999999 is written
- **THEN** it is stored as the `INT128` integer -(10^38 − 1) in the 16-byte layout
