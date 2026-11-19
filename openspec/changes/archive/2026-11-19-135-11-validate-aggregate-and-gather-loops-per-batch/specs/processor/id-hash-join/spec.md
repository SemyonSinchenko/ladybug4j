# Spec Delta

## ADDED Requirements

### Requirement: String payload gather per window
The gather of a UTF-8 payload column SHALL size the window's bytes once and reserve them once, look up a stored chunk's offsets, bytes and validity once per run of refs in the same chunk, and write the end offsets of the unmatched rows between matches without a copy or a call per row. Matched rows SHALL carry their stored value or null, every other row of the window an empty valid value, and the window's offsets SHALL ascend.

#### Scenario: Sparse matches across chunks
- **WHEN** a string payload stored across several chunks, with nulls, empty strings and values longer than 12 bytes, is gathered for refs alternating between chunks at sparse positions of a wider window, with unmatched rows before the first match, between matches and after the last one
- **THEN** every matched row equals its stored value or is null, every other row is an empty valid value, and every row starts where the previous one ends

#### Scenario: Gather within the allocation budget
- **WHEN** the same gather repeats in steady state
- **THEN** it allocates at most its view shells, independent of the window's rows
