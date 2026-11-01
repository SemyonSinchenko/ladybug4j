# Spec Delta

## MODIFIED Requirements

### Requirement: Node-table statistics
The system SHALL report each node table's cardinality from its persisted native table statistics. It SHALL report a per-column distinct-value estimate from the persisted HyperLogLog registers, computed exactly as native `HyperLogLog` estimates it. A column without a persisted HyperLogLog SHALL report no estimate; in the optimizer statistics its distinct-value entry is empty and marked `HEURISTIC`. It SHALL also report each column's persisted minimum and maximum, or no range when none is persisted.

#### Scenario: Cardinality matches the fixture
- **WHEN** statistics are read for every node table of the benchmark fixture database
- **THEN** each cardinality equals the row count recorded in the fixture manifest

#### Scenario: Distinct-value estimate matches native
- **WHEN** the distinct-value estimate of a fixture column is computed from its persisted registers
- **THEN** it equals the native estimate recorded for that column in the fixture manifest

#### Scenario: Missing HyperLogLog
- **WHEN** a column's persisted statistics have no HyperLogLog
- **THEN** the column reports no distinct-value estimate, its entry's source is `HEURISTIC`, and no value is guessed

#### Scenario: Column range matches native
- **WHEN** the range of an `INT64` or `DATE` fixture column is read
- **THEN** its minimum and maximum equal, bit for bit, the doubles native `v0.22.1` persisted for that column: integers widened to double and `DATE` as days since the epoch, as recorded in the fixture manifest

#### Scenario: Column without a range
- **WHEN** a column's persisted statistics carry no minimum and maximum, as native writes for `STRING` columns and for columns with no non-null value
- **THEN** the column reports no range and no range is guessed

### Requirement: Malformed statistics are rejected
Persisted statistics SHALL be validated before use. A register array of the wrong length, a register value outside the native range, a column count that differs from the table's columns, a catalog property without a stored column, a range-presence flag other than 0 or 1, or a persisted minimum greater than its maximum MUST fail with a deterministic format error naming the table and column. Nothing is published.

#### Scenario: Corrupt register array
- **WHEN** a fixture's statistics declare a HyperLogLog with a register array of the wrong length
- **THEN** reading fails with a format error naming the table and column

#### Scenario: Corrupt range flag
- **WHEN** a fixture's column statistics carry a range-presence byte of 2
- **THEN** reading fails with a format error naming the table and column, and no statistics are published

#### Scenario: Inverted range
- **WHEN** a fixture's column statistics persist a minimum greater than the maximum
- **THEN** reading fails with a format error naming the table and column, and no statistics are published

### Requirement: Statistics fixture
A small native database with the benchmark schema SHALL be generated reproducibly by the released `v0.22.1` oracle, with seeded skewed data. Its manifest SHALL record row and edge counts, native distinct-value estimates, native column minimums and maximums, and native `EXPLAIN LOGICAL` cardinalities for the queries the estimator tests use, along with the asset URL and SHA-256.

#### Scenario: Fixture check
- **WHEN** `check` runs
- **THEN** the statistics tests verify the committed fixture against its manifest hashes and recorded facts without invoking a native binary

#### Scenario: Opt-in regeneration
- **WHEN** the explicit opt-in regeneration task runs
- **THEN** it regenerates the facts from the released oracle and they equal the manifest
