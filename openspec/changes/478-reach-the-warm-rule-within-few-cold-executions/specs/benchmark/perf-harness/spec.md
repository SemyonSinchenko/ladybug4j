## MODIFIED Requirements

### Requirement: Memory limit and measurement-only engine options
The Java runner SHALL accept a per-query memory limit in measurement and load mode, every fork opening the database with the smaller of it and the budget, both recorded. It SHALL accept `--engine-option <name>=<value>`, described as for measurements only, for a fixed allowlist of internal settings, rejecting other names or invalid values, and an invalid limit, with code 2 before any query, and recording every option set in the result document's settings.

#### Scenario: Effective memory limit
- **WHEN** a query runs with a 24 GiB budget and a 20 GiB per-query limit, with a 4 GiB budget and an 8 GiB limit, and with `--query-memory-limit 0`
- **THEN** the effective limits are 20 GiB and 4 GiB with both values recorded, and the last exits with code 2 naming the option before any JVM starts

#### Scenario: Allowlist
- **WHEN** the runner's accepted engine options are listed, and the runner is started with `--engine-option buffer.pool=1g`
- **THEN** they are exactly `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `join.vectorIdHash`, `aggregate.directorySlots`, `codegen.tieredThreshold`, `codegen.adaptiveTimeBudgetMillis`, `codegen.warmUp` (`share` or `runs`), `codegen.stageSeed`, `codegen.vectorFlavors`, `scheduler.rowsPerWorker`, `scheduler.splitEveryNodeTable`, `execution.vectorCapacity`, `database.exclusiveReads`, `work.directory`, `work.stageProfiles`, `adjacency.temporal`, `graph.timeRespecting.sourceBatch`, `graph.timeRespecting.resultForms`, `graph.timeRespecting.dominance`, `graph.parallelWalkSources`, `optimizer.rules` and `optimizer.disabledRules`, and the unknown option exits with an error naming them and runs no query

#### Scenario: Options reach every process
- **WHEN** the runner runs with `region.chunkBytes=1048576`, `scheduler.rowsPerWorker=65536`, `scheduler.splitEveryNodeTable=true`, `database.exclusiveReads=true`, `join.vectorIdHash=true`, or `adjacency.temporal=off`, or `work.directory=/tmp/work`
- **THEN** every process uses that chunk size, one worker per 65,536 source rows up to the thread count, node-scan morsels of every node table split to eight per thread, exclusive reads, the vector internal-ID hash in hash joins, temporal adjacency `OFF`, or that work directory (spilling under its `spill` subdirectory with no quota; with `work.stageProfiles=true` also one stage profile shared by every fork, which without `work.directory` is rejected), the document's settings list the option, and a rows-per-worker value outside 1 to 16,777,216, an adjacency value other than `off`, `auto` or `eager:<table.property,...>`, or a relative work directory is rejected before any query
