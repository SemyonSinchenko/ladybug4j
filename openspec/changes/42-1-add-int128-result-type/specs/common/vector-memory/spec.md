## ADDED Requirements

### Requirement: INT128 execution layout
An `INT128` vector SHALL store each value in 16 little-endian bytes of two's complement, the low 64 bits first, with an Arrow-polarity validity bitmap. This is byte-identical to native `int128_t` and to Arrow `decimal128`. Reads and writes SHALL use the low and high 64-bit words and allocate no object per value.

#### Scenario: Boundary values round-trip
- **WHEN** `-2^127`, `-1`, `0`, `1`, `2^64`, and `2^127 − 1` and a null are written to an `INT128` vector and read back
- **THEN** each value's low and high words equal the written ones, and only the null position is invalid

#### Scenario: Sliced unaligned view
- **WHEN** an `INT128` vector is sliced at an unaligned byte position and read within its row range
- **THEN** values and validity come from the bounded slice without copying

#### Scenario: Native byte order
- **WHEN** the value `2^64 + 2` is written
- **THEN** its 16 bytes are `02 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00`
