# Spec Delta

## MODIFIED Requirements

### Requirement: Bounded worker pre-aggregation
Each worker SHALL pre-aggregate through a local directory with a fixed maximum capacity. The directory SHALL start at a small documented size. When it fills below the maximum, it SHALL grow geometrically, keeping its entries, instead of clearing. When the directory is full at the maximum, the worker SHALL clear it and continue, keeping the entries already stored in its partitions. Beyond the maximum, the directory's memory SHALL NOT grow with the number of distinct groups.

#### Scenario: Many distinct groups
- **WHEN** a worker aggregates ten times more distinct groups than its directory capacity
- **THEN** its directory bytes stay at the fixed capacity, and only partition chunks grow

#### Scenario: Few groups keep a small directory
- **WHEN** a worker aggregates batches at full batch capacity into ten distinct groups with the default directory capacity
- **THEN** its directory bytes are at most the documented initial size, far below the default capacity, and the profile reports no resets

#### Scenario: Growth is not a reset
- **WHEN** a single worker inserts more distinct groups than the initial directory holds but fewer than half the maximum capacity
- **THEN** the directory grows without clearing, and the profile reports as many entries stored as distinct groups and no resets
