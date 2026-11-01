# planner-statistics Specification

## Purpose

Reads the statistics a cost-based optimizer needs from a clean native `v0.22.1` database. These are table cardinalities, per-column HyperLogLog distinct-value estimates, per-direction relationship degree statistics, and primary-key index availability, collected read-only and with native semantics.

## Requirements

### Requirement: Node-table statistics
The system SHALL report each node table's cardinality from its persisted native table statistics. It SHALL report a per-column distinct-value estimate from the persisted HyperLogLog registers, computed exactly as native `HyperLogLog` estimates it. A column without a persisted HyperLogLog SHALL report no estimate; its optimizer statistics entry is empty and marked `HEURISTIC`. It SHALL also report each column's persisted minimum and maximum, or no range when none is persisted.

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

### Requirement: Relationship direction statistics
For each relationship table and stored direction, the system SHALL report the native planner statistics: row count, number of bound nodes with at least one edge, maximum degree, and whether every bound node has at most one edge. Degrees SHALL be read from CSR headers with committed visibility, as the stage-09 degree helpers do.

#### Scenario: Direction statistics match expansion
- **WHEN** direction statistics are computed for every relationship table of the benchmark fixture database
- **THEN** each row count equals the manifest's edge count, and the maximum degree and active-node count equal those obtained by expanding every bound node

#### Scenario: Unique bound keys
- **WHEN** a direction's maximum degree is at most one
- **THEN** it reports unique bound keys

#### Scenario: Header-only reads
- **WHEN** direction statistics are computed for a direction whose visibility tracks no hidden row
- **THEN** the counters show only CSR header pages read

### Requirement: Primary-key index availability
The system SHALL report, for each node table, the effective primary-key index mode `NATIVE`, `REBUILT`, or `SCAN`, taken from the index planning metadata, with the reason for `SCAN`. Reporting the mode MUST NOT build or load the index.

#### Scenario: Mode without side effects
- **WHEN** primary-key availability is reported for a table with a rebuildable index that is not yet built
- **THEN** the mode is `REBUILT`, and no rebuild memory is reserved

### Requirement: Statistics lifetime
Statistics SHALL be collected lazily per table, at most once per opened database. They hold no page lease, pin, or native buffer after collection. A collection call publishes its statistics only after every table it needs succeeds; failure or cancellation SHALL publish no statistics and release every lease and pin. A closed scope is reported as cancellation before any read.

#### Scenario: Collected once
- **WHEN** two statements that bind the same node and relationship tables are optimized against one open database
- **THEN** the node-table and direction statistics are each computed once

#### Scenario: Balanced resources
- **WHEN** statistics collection completes, fails, or is cancelled
- **THEN** lease, pin, and governor balances return to their baseline, and after failure or cancellation no table's statistics are cached

#### Scenario: Closed scope
- **WHEN** a collection is requested under a closed scope, including one that binds only node tables
- **THEN** it fails with a cancellation before any table statistics are computed, and nothing is cached

### Requirement: Statistics snapshot tag
Statistics SHALL be tagged with a snapshot identity derived from the database ID, the catalog and metadata page ranges, and the data-file page count of the header, which a native checkpoint rewrites.

#### Scenario: Checkpoint changes the tag
- **WHEN** two headers differ only in the catalog page range, the metadata page range, or the data-file page count, including changes to two fields that a linear fold would cancel
- **THEN** their snapshot tags differ

### Requirement: Concurrent collection
Concurrent statistics collections SHALL be serialized. A caller waits a bounded time and then fails deterministically.

#### Scenario: Bounded wait
- **WHEN** a collection waits for a concurrent collection longer than its bound
- **THEN** it fails deterministically and publishes nothing

### Requirement: Statistics fixture
A small native database with the benchmark schema SHALL be generated reproducibly by the released `v0.22.1` oracle, with seeded skewed data. Its manifest SHALL record row and edge counts, native distinct-value estimates, native column minimums and maximums, and native `EXPLAIN LOGICAL` cardinalities for the queries the estimator tests use, along with the asset URL and SHA-256.

#### Scenario: Fixture check
- **WHEN** `check` runs
- **THEN** the statistics tests verify the committed fixture against its manifest hashes and recorded facts without invoking a native binary

#### Scenario: Opt-in regeneration
- **WHEN** the explicit opt-in regeneration task runs
- **THEN** it regenerates the facts from the released oracle and they equal the manifest

### Requirement: Collected statistics are validated before publication
A statistics collection SHALL validate the checkpoint fingerprint after its last file read and before it caches any table's statistics. On a mismatch it SHALL cache nothing, release every lease and pin, leave the database stale, and fail with `LBJ-storage-database-changed`. A collection on a stale database SHALL fail with that diagnostic before any read.

#### Scenario: Collection overlapping a rewrite
- **WHEN** a page of the data file is rewritten while relationship direction statistics are being computed for a statement
- **THEN** optimization fails with `LBJ-storage-database-changed`, no table's statistics are cached, lease and pin balances return to their baselines, and the database is stale

#### Scenario: Collection on a stale database
- **WHEN** a statement is optimized on a database that is already stale and its tables' statistics are not yet cached
- **THEN** it fails with `LBJ-storage-database-changed` before any statistics page is read
