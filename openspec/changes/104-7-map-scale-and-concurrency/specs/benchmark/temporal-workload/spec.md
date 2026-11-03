# Spec Delta

## MODIFIED Requirements

### Requirement: Native benchmark runner
A stdlib-only script SHALL run a benchmark runner query file on the released `v0.22.1` `liblbug` through its C API. Without a client count, it SHALL run one fresh worker process per query and fork, one after another, each with a finite timeout. With a client count, it SHALL follow "Native runner load mode" instead. It SHALL verify the library's SHA-256 and reported version before running and SHALL NOT be part of `check`. A root `make` target SHALL start it with a finite overall timeout.

#### Scenario: Wrong library
- **WHEN** the library's SHA-256 differs from its pin
- **THEN** the runner exits with code 2 naming both hashes, and no worker starts

#### Scenario: Worker timeout
- **WHEN** a query's worker does not finish within its timeout
- **THEN** the worker is killed, the query is reported as `timeout`, the next query still runs, and the runner exits with code 1

## ADDED Requirements

### Requirement: Native runner load mode
With a client count `n`, the native runner SHALL start one fresh worker process under the fork timeout that opens the database read-only once with the given native thread count and runs `n` client threads. Each client SHALL use its own native connection and execute the queries in the per-client order the Java runner's load mode derives from the same seed. It SHALL use the Java runner's warm-up and measurement times, result verification, and load result document.

#### Scenario: Native load run
- **WHEN** a query file with two queries runs in native load mode with 4 clients
- **THEN** one worker process runs four native connections concurrently, and the load result document has `engine` set to `native` and the same fields as the Java runner's

#### Scenario: Same client order as the Java runner
- **WHEN** the Java and the native runner run the same query file in load mode with the same seed and client count
- **THEN** each client executes the queries in the same order in both runs

#### Scenario: Load worker timeout
- **WHEN** the native load worker does not finish within the fork timeout
- **THEN** it is killed, the run is reported as `timeout`, and the runner exits with code 1

### Requirement: Native load threads per query
In native load mode, a threads-per-query limit SHALL cap every client connection's native threads per execution, while the database keeps the given native thread count. Outside load mode the limit SHALL be refused with code 2.

#### Scenario: Threads per query
- **WHEN** a native load run is started with 7 threads and at most 1 thread per query
- **THEN** the database opens with 7 native threads, every client connection is limited to 1 thread per execution, and the document records both

#### Scenario: Threads per query outside load mode
- **WHEN** the native runner is started with a threads-per-query limit and no client count
- **THEN** it exits with code 2 naming the option, and no worker starts

### Requirement: Native load timing
In native load mode, each timed execution SHALL span the native execution call until the native result is complete, as in measurement mode. Reading the result for verification SHALL stay outside the timed window, and the client's next execution SHALL start only after it.

#### Scenario: Verification outside the timed window
- **WHEN** a native load client executes a query with a large result
- **THEN** the recorded latency covers the execution call only, and the client reads and checks the result before its next execution starts

