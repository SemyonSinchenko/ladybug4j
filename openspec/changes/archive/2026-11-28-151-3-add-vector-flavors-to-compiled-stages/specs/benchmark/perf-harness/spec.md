## MODIFIED Requirements

### Requirement: Measurement-only engine options
The Java runner SHALL accept `--engine-option <name>=<value>` for an allowlist of existing internal settings: `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `aggregate.directorySlots`, `codegen.tieredThreshold`, `codegen.adaptiveTimeBudgetMillis`, `codegen.vectorFlavors`, `scheduler.rowsPerWorker`, `database.exclusiveReads`, and `adjacency.temporal`. It SHALL reject any other name or an invalid value before running a query, record every option set in the result document, and describe the option as for measurements only.

#### Scenario: Unknown option
- **WHEN** the runner is started with `--engine-option buffer.pool=1g`
- **THEN** it exits with an error naming the allowed options and runs no query

#### Scenario: Recorded option
- **WHEN** the runner runs with `--engine-option region.chunkBytes=1048576`
- **THEN** every process uses that chunk size and the result document's settings list the option

#### Scenario: Minimum morsels per worker
- **WHEN** the runner runs with `--engine-option scheduler.rowsPerWorker=65536`
- **THEN** every pipeline whose source reports its work runs one worker per 65,536 rows, rounded up, up to the thread count, and a value outside 1 to 16,777,216 is rejected before any query

#### Scenario: Exclusive reads
- **WHEN** the runner runs with `--engine-option database.exclusiveReads=true`
- **THEN** every process opens its database with exclusive reads, and the result document's settings list the option

#### Scenario: Temporal adjacency ablation
- **WHEN** the runner runs with `--engine-option adjacency.temporal=off`
- **THEN** every process opens its database with temporal adjacency `OFF`, a value other than `off`, `auto` or `eager:<table.property,...>` is rejected before any query, and the result document's settings list the option
