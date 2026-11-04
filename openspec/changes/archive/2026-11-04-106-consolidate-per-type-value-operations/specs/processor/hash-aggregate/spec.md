# Spec Delta

## ADDED Requirements

### Requirement: MIN and MAX use the comparison definitions
`MIN` and `MAX` SHALL order values through the same per-value comparison definitions that the scalar `<` and `>` comparisons use for `BOOL`, `INT64` and `INT32`, and through the native string byte order for `STRING`, whether the stored state is inline or out of line. The value-type dispatch SHALL happen once per update call, not per row.

#### Scenario: Agreement with the comparison definitions
- **WHEN** `MIN` and `MAX` run over seeded random values of `BOOL`, `INT64`, `DATE` and `STRING`, including extremes, ties, empty strings, strings of exactly 12 bytes, and longer strings sharing a 12-byte prefix
- **THEN** each result equals the minimum or maximum found by pairwise comparison with the scalar comparison definitions

### Requirement: Group keys copied out per value form
The aggregate and DISTINCT scans SHALL copy group keys to their output through the shared hash-table column gather, and SHALL count the copied bytes as the real width of each key value.

#### Scenario: Every key form copied out
- **WHEN** a grouped aggregate and a DISTINCT run over keys of every type the aggregate operators accept, with a null group
- **THEN** every emitted key and null equals the input group key, and the copied-bytes counter equals the sum of each emitted key's width, string bytes plus four bytes per string row, and sixteen bytes per internal ID
