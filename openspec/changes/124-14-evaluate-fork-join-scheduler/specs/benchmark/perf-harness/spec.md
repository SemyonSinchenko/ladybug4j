# Spec Delta

## MODIFIED Requirements

### Requirement: Measurement-only engine options
The Java runner SHALL accept `--engine-option <name>=<value>` for an allowlist of existing internal settings: `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `aggregate.directorySlots`, `codegen.tieredThreshold`, `codegen.adaptiveBatchThreshold`, and, while the scheduler experiment is open, `scheduler.forkJoin`. It SHALL reject any other name or an invalid value before running a query, record every option set in the result document, and describe the option as for measurements only.

#### Scenario: Unknown option
- **WHEN** the runner is started with `--engine-option buffer.pool=1g`
- **THEN** it exits with an error naming the allowed options and runs no query

#### Scenario: Recorded option
- **WHEN** the runner runs with `--engine-option region.chunkBytes=1048576`
- **THEN** every process uses that chunk size and the result document's settings list the option
