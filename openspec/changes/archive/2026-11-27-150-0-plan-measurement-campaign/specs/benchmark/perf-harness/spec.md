## ADDED Requirements

### Requirement: Process start-to-ready timing
Each runner fork SHALL record the wall time from its process spawn to its exit, measured by the launcher, and the time from its spawn to the instant before `Database.open`, from the launcher's spawn instant and the worker's wall-clock instant before the open (the kernel's process start instant is off by up to a second). The native runner SHALL record the same two times, its start-to-open time covering interpreter start and library load. Both SHALL appear in the fork's cold record.

#### Scenario: JVM start is visible
- **WHEN** a fork runs one query
- **THEN** its cold record holds a positive start-to-open time and a spawn-to-exit time no smaller than the sum of its cold phases

### Requirement: Cold first batch
The cold run SHALL record the time from the start of its execution to its first result batch, next to its full drain time.

#### Scenario: First batch before drain
- **WHEN** a cold run returns several batches
- **THEN** its first-batch time is positive and no larger than its drain time

### Requirement: Page-cache drop before a fork
The Java and the native runner SHALL accept `--drop-page-cache`, which syncs and drops the operating system page cache before every fork. A runner that cannot drop the cache SHALL refuse to start with a diagnostic, before any fork runs.

#### Scenario: Missing privilege refused
- **WHEN** `--drop-page-cache` is given and the cache cannot be dropped
- **THEN** the runner exits with a usage error naming the option, and no fork starts

### Requirement: Repeated cold forks
The runners SHALL accept `--cold-repeats n`, which runs `n` forks per cell that each record only the cold run, with no warm-up and no measured window.

#### Scenario: Cold-only forks
- **WHEN** a query runs with `--cold-repeats 3`
- **THEN** the result holds three cold records for it and no warm statistics

### Requirement: Fixed execution series
The runners SHALL accept `--series n`, which times `n` consecutive executions per fork after the cold run, with no warm-up stop rule, and records every execution time in order.

#### Scenario: Series length
- **WHEN** a query runs with `--series 200 --forks 2`
- **THEN** each fork records 200 execution times in execution order

### Requirement: LDBC SF10 dataset
The dataset builder SHALL build LDBC SNB Interactive v1 at scale factor 10 from the pinned archive `social_network-sf10-CsvBasic-StringDateFormatter.tar.zst`, verified by its pinned size and SHA-256, with the released `lbug_cli` v0.22.1. It SHALL record the build time and the database size in the build record.

#### Scenario: Corrupt archive refused
- **WHEN** the downloaded SF10 archive's SHA-256 differs from the pin
- **THEN** the build fails before extraction, naming the archive
