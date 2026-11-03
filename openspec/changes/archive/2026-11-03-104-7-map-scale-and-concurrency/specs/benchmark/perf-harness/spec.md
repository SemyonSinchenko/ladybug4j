# Spec Delta

## MODIFIED Requirements

### Requirement: Prebuilt database acceptance
A pinned prebuilt database file SHALL be accepted only if its header reports storage version 49 and no WAL or shadow file accompanies it, or if the manifest pins a conversion for it. A pinned conversion SHALL name the source storage version, open a copy of the verified download once read-write with the pinned `v0.22.1` `lbug_cli`, run one read query, and close it cleanly. The converted file SHALL then report storage version 49, have no WAL or shadow file next to it, and match the native table counts the manifest records; otherwise the command SHALL refuse and remove it. Because two conversions of the same source are not byte-identical, a converted file SHALL be verified by version and counts, never by a file hash. Downloaded and converted datasets SHALL be stored only under the git-ignored build cache and SHALL NOT be used by `./gradlew check`.

#### Scenario: Wrong storage version
- **WHEN** a pinned prebuilt database's header reports a storage version other than 49 and the manifest pins no conversion for it
- **THEN** the command refuses, naming the found and the required version, and removes the downloaded file

#### Scenario: Prebuilt with a WAL
- **WHEN** a pinned prebuilt dataset includes a `.wal` or `.shadow` file
- **THEN** the command refuses, naming that file

#### Scenario: Pinned conversion
- **WHEN** a pinned prebuilt database reports the source storage version its conversion names
- **THEN** the command converts a copy with the pinned `lbug_cli`, the result reports storage version 49 with no WAL or shadow file, its native table counts match the manifest, and only the converted file remains in the build cache

#### Scenario: Conversion with a different source version
- **WHEN** a pinned prebuilt database reports a storage version other than the one its conversion names
- **THEN** the command refuses before running `lbug_cli`, naming both versions, and removes the download

#### Scenario: Converted counts differ
- **WHEN** a converted database's native count for a table differs from the manifest
- **THEN** the command refuses naming the table and both counts, and removes the converted file

### Requirement: Committed dataset manifest
A committed dataset manifest SHALL pin every dataset input: archive URLs with SHA-256 and size, the `lbug_cli` and `liblbug` assets, and the SHA-256 of each vendored schema, COPY, and query file used. For SF0.1 it SHALL record the native row count of every node and relationship table and the native result of every compatibility query. For SF1 and for every converted prebuilt database it SHALL record the native row count of every node and relationship table. It SHALL NOT record database file bytes or hashes, which vary per build.

#### Scenario: Manifest pins the workload
- **WHEN** the manifest is read
- **THEN** each query file it lists carries a SHA-256 equal to that file's checksum in the workload provenance, and the schema and COPY files carry SHA-256 values equal to their vendored files

#### Scenario: Manifest records SF0.1 facts
- **WHEN** the manifest is read
- **THEN** it holds a native row count for each of the 8 node tables and 23 relationship tables, and a native result for each of the 30 LDBC regression queries

#### Scenario: Manifest records SF1 and converted counts
- **WHEN** the manifest is read
- **THEN** the SF1 entry has an archive SHA-256 and size and a native row count for each of its node and relationship tables, and each converted prebuilt database has a native row count for each of its node and relationship tables

#### Scenario: Relationship counts read the CSR
- **WHEN** the manifest records a relationship table's row count
- **THEN** its query counts the source node's primary key over the extension, `MATCH (a:A)-[:R]->(b:B) RETURN COUNT(a.ID)`, not `COUNT(*)`, so the count is not rewritten to `COUNT_REL_TABLE`

### Requirement: One fresh JVM per query, mode and fork
Without a client count, each combination of query, execution mode and fork index SHALL run in its own freshly started JVM, which opens the database once and prepares the query once. The runner SHALL run these JVMs one at a time. For each query it SHALL run every requested mode before the next query starts, rotating the mode order by one position from one query to the next. With a client count, the runner SHALL follow "Load mode" instead.

#### Scenario: Modes interleaved per query
- **WHEN** a query file with queries `a` and `b` runs with modes `interpreted`, `eager` and `tiered` and one fork
- **THEN** six JVMs run one after another, in the order `a/interpreted`, `a/eager`, `a/tiered`, `b/eager`, `b/tiered`, `b/interpreted`

#### Scenario: Forks never overlap
- **WHEN** a run with several queries, modes and forks executes
- **THEN** no two runner JVMs are alive at the same time

## ADDED Requirements

### Requirement: LSQB query set
A vendored LSQB query set SHALL hold the LSQB pattern-counting queries adapted to the schema of the pinned LSQB database, each with its upstream source, license, and the adaptation made, and the manifest SHALL pin each query file's SHA-256.

#### Scenario: Unsupported in Ladybug4j
- **WHEN** an LSQB query needs a feature Ladybug4j does not implement yet
- **THEN** the benchmark runner reports it as `unsupported` with its stable diagnostic, and the query stays in the set

### Requirement: LSQB native results
For each LSQB query the manifest SHALL record the native result captured with the released `liblbug` with 1 and 4 native threads, or the native error when native Ladybug rejects the query. An offline check SHALL fail when a vendored query has no capture or when the two thread counts disagree.

#### Scenario: Captured query
- **WHEN** an LSQB query runs natively with 1 and 4 threads on the converted database
- **THEN** both runs return the same count, and the manifest records it for the query

#### Scenario: Query without capture
- **WHEN** an LSQB query file is added without a native capture
- **THEN** the offline check fails naming the query

### Requirement: Load mode
With a client count `n`, the runner SHALL run, per execution mode, one fresh JVM that opens the database once and runs `n` client threads. Each client SHALL use its own connection, prepare every query once, and execute them in a per-client order derived from a fixed seed, draining every result. The runner SHALL measure for a fixed time after a warm-up time, then stop the clients within the join timeout. A client count that is not a positive integer SHALL fail with code 2 before any JVM starts.

#### Scenario: Several clients
- **WHEN** a query file with two queries runs in load mode with 4 clients, 2 s of warm-up and 5 s of measurement
- **THEN** one JVM per mode runs, four connections execute concurrently, and the result holds every query's count of measured executions and its latency statistics

#### Scenario: Normal options apply
- **WHEN** a load run is started with a worker count, a memory budget, a CPU list, and a JVM option
- **THEN** the load JVM opens the database with that worker count and memory budget, runs on those CPUs, and has that JVM option

#### Scenario: Invalid client count
- **WHEN** the runner is asked for 0 clients
- **THEN** it exits with code 2 naming the client count, and no JVM starts

### Requirement: Load mode verifies every result
In load mode, every execution's row count and order-insensitive checksum SHALL equal that query's first execution in the same JVM; otherwise the run SHALL be reported as `mismatch` with no statistics.

#### Scenario: Unstable result under load
- **WHEN** one execution in load mode returns a different row count than the query's first execution
- **THEN** the run is reported as `mismatch` with no statistics, and the runner exits with code 1

### Requirement: Load result document
A load mode run SHALL write one JSON document with its own schema identifier, the run-level fields of the benchmark result document, and the client count, seed, warm-up and measurement times. Per mode it SHALL hold the measured executions, the executions per second, and the process CPU time. Per query and mode it SHALL hold the status, measured executions, executions per second, and latency median, p95, p99, and maximum. The native runner SHALL write the same document with `engine` `native`.

#### Scenario: Complete load document
- **WHEN** a load run of one mode completes
- **THEN** the document holds every field above, and the sum of the per-query measured executions equals the mode's total

#### Scenario: Help names the load document
- **WHEN** a load document is written
- **THEN** its top-level and per-query fields are exactly the ones the help names for load mode
