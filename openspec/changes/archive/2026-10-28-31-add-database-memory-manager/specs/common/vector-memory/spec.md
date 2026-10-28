# Spec Delta

## ADDED Requirements

### Requirement: Query governor under the database budget
Each query's memory governor SHALL be a child of its database's memory budget and reserve from the
`EXECUTION` pool. A governor admission SHALL succeed only when it fits both the query's limit and
the database budget. Bytes the governor admits SHALL stay reserved in the budget until they are
physically released, including bytes of results that outlive the query scope.

#### Scenario: Query limit denies first
- **WHEN** a reservation fits the database budget but exceeds the query's own limit
- **THEN** it is denied immediately with the existing limit error and the database budget is unchanged

#### Scenario: Budget denies a query within its limit
- **WHEN** a reservation fits the query's limit but not the database budget after eviction and the bounded wait
- **THEN** it fails with the managed memory error and the governor's outstanding total is unchanged

#### Scenario: Result bytes stay accounted
- **WHEN** a query returns a result and its query scope closes
- **THEN** the result's bytes remain reserved in `EXECUTION` under the query's holder until the result is closed, and then return to zero

### Requirement: Database-level structures reserve from the budget
Memory that the database holds across queries, such as rebuilt indexes and planner statistics
state, SHALL be reserved from the `DERIVED` pool of the same budget under a named holder, never
from a private governor with its own limit.

#### Scenario: Index rebuild is accounted
- **WHEN** an index is rebuilt in memory after open
- **THEN** its bytes appear in `DERIVED` under the database's derived holder, and a rebuild larger than the `DERIVED` share is denied and takes its disclosed fallback

## MODIFIED Requirements

### Requirement: Lock-light memory admission
Small allocations SHALL be admitted without a process-wide monitor, by drawing on bounded per-worker credit reserved from an atomically updated global budget. Unused credit SHALL count against the hard limit, SHALL be bounded per worker, and SHALL return to the budget when the worker closes or a denial would otherwise occur. The global budget of a worker's credit SHALL be its query governor, which in turn reserves from the database budget, so the database budget is reached only when credit is refilled or returned.

#### Scenario: Hard limit holds under concurrency
- **WHEN** many workers concurrently allocate and release buffers near the limit
- **THEN** outstanding bytes, including unused credit, never exceed the limit at any observed instant

#### Scenario: Denial after reclaiming own credit
- **WHEN** a worker's request exceeds its credit and the global budget cannot supply a new credit chunk
- **THEN** the worker returns its unused credit, retries the exact request once, and on failure raises the deterministic limit error reporting credit still held by other workers

#### Scenario: Exact accounting at scope close
- **WHEN** every worker and scope of an execution has closed, including after failure or cancellation
- **THEN** current, reserved, and credit bytes are zero and the governor's totals reconcile with the per-owner allocations

#### Scenario: Credit held under the database budget
- **WHEN** workers of two queries hold unused credit
- **THEN** that credit counts against both its query's limit and the database budget's `EXECUTION` usage, and returns to both when the workers close
