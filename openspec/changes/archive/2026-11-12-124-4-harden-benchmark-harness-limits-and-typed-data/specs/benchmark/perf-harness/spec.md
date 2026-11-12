# Spec Delta

## ADDED Requirements

### Requirement: Per-query memory limit option
The benchmark runner SHALL accept a per-query memory limit, in measurement mode and load mode, and every worker SHALL open the database with it. The effective limit SHALL be the smaller of this limit and the memory budget. The result document SHALL record both. An invalid size SHALL fail with code 2 before any JVM starts.

#### Scenario: Explicit limit below the budget
- **WHEN** a query runs with a 24 GiB budget and a 20 GiB per-query limit
- **THEN** the worker's effective per-query limit is 20 GiB, and the document records both values

#### Scenario: Limit above the budget
- **WHEN** a query runs with a 4 GiB budget and an 8 GiB per-query limit
- **THEN** the effective per-query limit is 4 GiB

#### Scenario: Invalid limit
- **WHEN** the runner is started with `--query-memory-limit 0`
- **THEN** it exits with code 2 naming the option, and no JVM starts

### Requirement: Typed data without native divergences
The typed experiment generator SHALL NOT write a negative zero, and its group-by queries over floating-point columns SHALL use only order-independent aggregates, so every typed query has one correct result at every worker count.

#### Scenario: No negative zero
- **WHEN** the generator writes scale `small`
- **THEN** no FLOAT or DOUBLE field is a negative zero

#### Scenario: Group over a floating column
- **WHEN** the group-by query of a DOUBLE column runs at 4 workers in two executions
- **THEN** both executions return the same rows and checksum
