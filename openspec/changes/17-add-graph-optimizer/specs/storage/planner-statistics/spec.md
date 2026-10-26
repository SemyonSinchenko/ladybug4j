# Spec Delta

## Purpose

Reads the statistics a cost-based optimizer needs from a clean native `v0.21.1` database. These are table cardinalities, per-column HyperLogLog distinct-value estimates, per-direction relationship degree statistics, and primary-key index availability, collected read-only and with native semantics.

## ADDED Requirements

### Requirement: Node-table statistics
The system SHALL report each node table's cardinality from its persisted native table statistics. It SHALL report a per-column distinct-value estimate from the persisted HyperLogLog registers, computed exactly as native `HyperLogLog` estimates it. A column without a persisted HyperLogLog SHALL report no estimate.

#### Scenario: Cardinality matches the fixture
- **WHEN** statistics are read for every node table of the benchmark fixture database
- **THEN** each cardinality equals the row count recorded in the fixture manifest

#### Scenario: Distinct-value estimate matches native
- **WHEN** the distinct-value estimate of a fixture column is computed from its persisted registers
- **THEN** it equals the native estimate recorded for that column in the fixture manifest

#### Scenario: Missing HyperLogLog
- **WHEN** a column's persisted statistics have no HyperLogLog
- **THEN** the column reports no distinct-value estimate, and no value is guessed

### Requirement: Malformed statistics are rejected
Persisted statistics SHALL be validated before use. A register array of the wrong length, a register value outside the native range, or a column count that differs from the table's columns MUST fail with a deterministic format error. Nothing is published.

#### Scenario: Corrupt register array
- **WHEN** a fixture's statistics declare a HyperLogLog with a register array of the wrong length
- **THEN** reading fails with a format error naming the table and column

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

### Requirement: Statistics lifetime and snapshot tag
Statistics SHALL be collected lazily per table, at most once per opened database, and tagged with that database's snapshot identity. They hold no page lease, pin, or native buffer after collection. Collection failure or cancellation SHALL publish no statistics and release every lease and pin.

#### Scenario: Collected once
- **WHEN** two statements that bind the same relationship table are optimized against one open database
- **THEN** its direction statistics are computed once

#### Scenario: Balanced resources
- **WHEN** statistics collection completes, fails, or is cancelled
- **THEN** lease, pin, and governor balances return to their baseline

### Requirement: Benchmark-schema statistics fixture
A small native database with the benchmark schema SHALL be generated reproducibly by the released `v0.21.1` oracle, with seeded skewed data. Its manifest SHALL record row and edge counts, native distinct-value estimates, and native `EXPLAIN LOGICAL` cardinalities for the queries the estimator tests use, along with the asset URL and SHA-256.

#### Scenario: Fixture check
- **WHEN** the fixture checker runs
- **THEN** it regenerates the recorded facts from the oracle and they equal the manifest
