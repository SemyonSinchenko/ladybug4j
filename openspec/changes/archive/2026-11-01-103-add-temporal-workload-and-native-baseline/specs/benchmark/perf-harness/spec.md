# Spec Delta

## MODIFIED Requirements

### Requirement: Benchmark result document
The runner SHALL write one JSON document with a schema identifier, `engine` set to `ladybug4j`, the engine version, the runner settings, the JVM version, vendor and flags of the forks, the engine options, the operating system, the machine facts, and the database path, header storage version, size and SHA-256. Per query and mode it SHALL hold the status and, when measured, the statistics, cold timings, warm-up facts, rows and both checksums. The same schema SHALL also carry native Ladybug results: `engine` set to `native`, mode `native`, and null for every JVM and code generation fact.

#### Scenario: Complete document
- **WHEN** a run of one supported query in one mode completes
- **THEN** the document holds every field above, its storage version is 49, and its database SHA-256 equals the database file's checksum

#### Scenario: Document written whole
- **WHEN** a run is stopped between two forks
- **THEN** the output path holds either no document or a complete earlier one, never a partial document

#### Scenario: Database unchanged
- **WHEN** a run over a committed fixture database completes
- **THEN** the database files are byte-identical before and after

#### Scenario: Native document accepted
- **WHEN** the document tests read a committed sample document with `engine` set to `native`
- **THEN** it has exactly the documented top-level and per-query fields, its mode is `native`, and its JVM, code generation and C2 facts are null

### Requirement: Result checksums
Each execution SHALL compute an order-sensitive checksum and an order-insensitive checksum of its result from the logical values of every column and row, independent of batch boundaries, slicing and offset width. Committed test vectors SHALL pin both checksums for every exportable logical type, nulls included, so another engine's runner can reproduce them. They SHALL also pin `TIMESTAMP`, `DECIMAL` and `INTERVAL`, which native results carry before Ladybug4j exports them; a type becomes covered by the Java checksum when it becomes exportable.

#### Scenario: Test vectors
- **WHEN** the checksum is computed over each committed test vector whose types are all exportable
- **THEN** both checksums equal the committed values

#### Scenario: Batch boundaries do not matter
- **WHEN** the same rows are split into batches in two different ways
- **THEN** both checksums are equal for the two splits

#### Scenario: Row order
- **WHEN** two results hold the same rows in different orders
- **THEN** their order-insensitive checksums are equal and their order-sensitive checksums differ

#### Scenario: Temporal and decimal vectors
- **WHEN** the committed test vectors are read
- **THEN** they hold vectors for `TIMESTAMP`, `DECIMAL` with at least two scales, and `INTERVAL`, each with a null, and a vector of an exportable type is never skipped
