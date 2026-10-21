# Spec Delta

## ADDED Requirements

### Requirement: UTF-8 row range access
A UTF-8 vector SHALL expose each logical row's validated byte offset and byte length to execution callers without materializing a per-row `MemorySegment` slice or copying row bytes.

#### Scenario: Whole-column row access
- **WHEN** a kernel iterates the rows of a UTF-8 vector
- **THEN** it obtains one data segment for the vector and per-row offset and length pairs from the vector's validated offsets, and no per-row segment is created

#### Scenario: Sliced row access
- **WHEN** a UTF-8 vector is sliced
- **THEN** row offsets are translated by the slice base and remain inside the vector's data segment

#### Scenario: Malformed row range
- **WHEN** a caller requests a row outside the vector's logical row range or a non-UTF-8 vector
- **THEN** the offset and length accessors fail before returning bytes
