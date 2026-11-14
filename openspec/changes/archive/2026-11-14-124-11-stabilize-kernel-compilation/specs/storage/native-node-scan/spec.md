# Spec Delta

## MODIFIED Requirements

### Requirement: Block bit-unpacking
Integer bit-packed segments SHALL decode full 32-value chunks with per-width unpack routines generated at build time from one definition, and SHALL use the per-value path only at page edges. Decoded values SHALL equal the per-value decoder and the native oracle for every bit width, frame-of-reference offset, sign, and edge position. Every generated routine SHALL compile at every JIT tier: a routine unpacks its chunk in parts of at most 8 values per generated method, or as one bulk copy where the raw values are the chunk's bytes, and a test SHALL fail when any routine's compilation fails at the C1 profiling tier.

#### Scenario: Every width agrees
- **WHEN** random chunks of every bit width from 1 to 64, with and without frame-of-reference offsets and negative values, are decoded through the block and the per-value paths
- **THEN** both produce identical values, including partial chunks at page starts and ends

#### Scenario: Fixtures still match
- **WHEN** the native node-scan and CSR fixtures are scanned
- **THEN** every decoded value equals the native oracle's

#### Scenario: Every routine compiles at the profiling tier
- **WHEN** a fresh JVM whose top JIT tier is C1's profiling tier calls every unpack routine often enough to compile it
- **THEN** no compilation of an unpack routine fails
