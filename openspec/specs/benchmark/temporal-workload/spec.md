# benchmark/temporal-workload Specification

## Purpose
Defines the temporal transaction-graph workload that tests the predicate-heavy and temporal half of the research thesis: the native facts behind hypotheses H1–H3, a deterministic dataset generator, the query classes with their controls, the native Ladybug runner, and the native results that later changes compare against.

## Requirements

### Requirement: Hypothesis verdicts at the tag
A committed provenance file in `fixtures/native-v49/provenance/` SHALL record, for each of H1, H2 and H3, a verdict `confirmed` or `rejected` and the facts it rests on, each with a source path and line range at `v0.22.1`, or with a native `EXPLAIN` capture of a workload query. An offline check run by `check` SHALL fail when a hypothesis has no verdict or a verdict has no cited fact.

#### Scenario: Every hypothesis decided
- **WHEN** the offline check reads the provenance file
- **THEN** it finds exactly one verdict for each of H1, H2 and H3, and every verdict cites at least one source location or `EXPLAIN` capture

#### Scenario: Missing verdict
- **WHEN** the provenance file lacks a verdict for H2
- **THEN** `check` fails naming H2

### Requirement: Adjacency order and relationship statistics facts
The provenance file SHALL state, with source locations, the order of a node's adjacency inside a CSR node group after `COPY` and after `CHECKPOINT`, and whether native storage keeps statistics or zone maps over relationship property columns and whether the planner or scan uses them to skip edges. H1 SHALL be `confirmed` only if adjacency is not ordered by an edge property and no such statistic skips edges for a window predicate.

#### Scenario: H1 rests on both facts
- **WHEN** the provenance file records H1 as `confirmed`
- **THEN** it records an adjacency-order fact and a relationship-statistics fact, each with a source location

#### Scenario: Statistics prune edges
- **WHEN** the source at the tag shows that a scan skips relationship chunks by a per-chunk minimum and maximum of a property
- **THEN** H1 is recorded as `rejected`, and its class A queries stay in the workload as controls

### Requirement: Native plan shapes for H2 and H3
The provenance file SHALL hold the native `EXPLAIN` output, captured with the released `liblbug` from the exact query text, of one class B and one class C workload query. It SHALL state where the predicate relating two edges runs relative to both extends, and whether the recursive plan enumerates paths before the predicate over `rels(p)` filters them.

#### Scenario: Class B plan recorded
- **WHEN** the provenance file is read
- **THEN** it holds the `EXPLAIN` output of a named class B query and names the operator that evaluates the predicate over both edges

#### Scenario: Class C plan recorded
- **WHEN** the provenance file is read
- **THEN** it holds the `EXPLAIN` output of a named class C query and states whether the path predicate runs after the recursive extend has produced every path up to the bound

### Requirement: Deterministic temporal dataset generator
A stdlib-only generator SHALL write the CSV files of the temporal transaction graph from a named scale and a seed, using its own pseudo-random generator so that output does not depend on the Python version or platform. The same scale and seed SHALL produce byte-identical files.

#### Scenario: Repeated generation
- **WHEN** the generator runs twice with the same scale and seed into two directories
- **THEN** every CSV file is byte-identical between the two directories

#### Scenario: Unknown scale
- **WHEN** the generator is asked for a scale that the dataset manifest does not define
- **THEN** it fails before writing any file, naming the scale and the defined scales

### Requirement: Temporal dataset schema
The dataset SHALL have node tables `Account` (`createdAt TIMESTAMP`), `Person`, `Company` and `Merchant`, each keyed by `id INT64`, and relationship tables `Transfer` (`ts TIMESTAMP`, `amount DECIMAL(18,2)`, `currency STRING`, `channel STRING`), `Owns`, `SignedIn` (`ts TIMESTAMP`) and `Withdraw` (`ts TIMESTAMP`, `amount DECIMAL(18,2)`). Its DDL and `COPY` files SHALL be committed and pinned in the dataset manifest.

#### Scenario: Built schema
- **WHEN** a temporal database is built at any scale
- **THEN** its catalog holds those node and relationship tables, and every property named above has the stated type

### Requirement: Temporal dataset shape
At every defined scale, `Transfer` out-degrees SHALL be heavy-tailed, some account pairs SHALL be joined by many parallel `Transfer` edges, and the generator SHALL plant fan-in bursts, fan-out bursts, relay chains with increasing timestamps, amounts just below a reporting threshold, and cycles within a time window. Each planted pattern SHALL be counted in the manifest.

#### Scenario: Planted patterns found natively
- **WHEN** the native compatibility results of a scale are captured
- **THEN** every class B and class C query that targets a planted pattern returns at least as many matches as the manifest counts for that pattern at that scale

#### Scenario: Parallel edges present
- **WHEN** the native table facts of a scale are captured
- **THEN** the maximum number of `Transfer` edges between one ordered account pair is at least 10

### Requirement: Scales and pinned outputs
The dataset manifest SHALL define the scales `tiny`, `small`, `medium` and `large` with their parameters and seed, and pin the SHA-256 and size of every generated CSV file for `tiny` and `small`. `check` SHALL regenerate `tiny` offline and compare it with its pins. `medium` and `large` are maintainer-built and SHALL NOT run in `check`.

#### Scenario: Tiny scale checked in the gate
- **WHEN** `./gradlew check` runs in a fresh clone
- **THEN** it regenerates the `tiny` CSV files into a temporary directory, compares them with their pins, and uses no network, native binary or library

#### Scenario: Generator changed
- **WHEN** a change to the generator alters one `tiny` CSV file
- **THEN** `check` fails naming the file and both checksums

### Requirement: Temporal database build
One command SHALL build a temporal database at a named scale with the pinned released `lbug_cli`, verifying the binary and the generated CSV pins first, and ending with `CHECKPOINT`. It SHALL meet the same checkpointed, local and build-record rules as the LDBC dataset build, carry a finite timeout, and SHALL NOT be part of `check`.

#### Scenario: Small scale builds
- **WHEN** the build command runs for scale `small`
- **THEN** the database exists under the git-ignored build cache with no WAL or shadow file next to it, its build record holds the database SHA-256 and the `lbug_cli` identity, and `git status --porcelain` reports no change

#### Scenario: CSV pin mismatch
- **WHEN** a generated `small` CSV file differs from its pin
- **THEN** the build fails naming the file before running `lbug_cli`, and no database is created

### Requirement: Temporal query files
The workload SHALL be committed `.cypher` files listed in query files of the benchmark runner's format. Every query SHALL be accepted by native `v0.22.1`, use literals instead of parameters, and return only columns whose result checksum is defined and exact; it SHALL NOT return `FLOAT` or `DOUBLE` columns. The dataset manifest SHALL pin each query file's SHA-256.

#### Scenario: Native accepts every query
- **WHEN** the native results are captured at scale `tiny`
- **THEN** every workload query prepares and runs without error

#### Scenario: Floating-point output rejected
- **WHEN** a captured query's result has a `DOUBLE` column
- **THEN** the capture fails naming the query and the column

### Requirement: Query classes and controls
The workload SHALL hold class A (window, threshold, `date_trunc`, velocity and `CASE` predicates on edge properties), class B (predicates relating two edges of one pattern: relay pairs and fan-in within a window), and class C (paths of length bound 2, 3 and 4 with increasing timestamps and a total window, each in existence, counting and endpoint form). Every class A, B and C query SHALL have a control with the same pattern and no temporal predicate.

#### Scenario: Class C grid
- **WHEN** the class C query file is read
- **THEN** it holds one query for each combination of length bound 2, 3 and 4 with existence, counting and endpoint form

#### Scenario: Every query has its control
- **WHEN** the offline check reads the query files
- **THEN** every class A, B and C query names a control query that exists in the workload, and no control names a control

### Requirement: Native benchmark runner
A stdlib-only script SHALL run a benchmark runner query file on the released `v0.22.1` `liblbug` through its C API. Without a client count, it SHALL run one fresh worker process per query and fork, one after another, each with a finite timeout. With a client count, it SHALL follow "Native runner load mode" instead. It SHALL verify the library's SHA-256 and reported version before running and SHALL NOT be part of `check`. A root `make` target SHALL start it with a finite overall timeout.

#### Scenario: Wrong library
- **WHEN** the library's SHA-256 differs from its pin
- **THEN** the runner exits with code 2 naming both hashes, and no worker starts

#### Scenario: Worker timeout
- **WHEN** a query's worker does not finish within its timeout
- **THEN** the worker is killed, the query is reported as `timeout`, the next query still runs, and the runner exits with code 1

### Requirement: Native runner protocol
Each worker SHALL time the database open, the preparation and the first execution separately as the cold run, then warm up and measure with the same settings and statistics as the benchmark runner. Each measured time SHALL span the native execution call until the native result is complete. The runner SHALL accept a worker count and an optional CPU list applied to every worker.

#### Scenario: Cold and warm timings
- **WHEN** one query runs with two forks
- **THEN** its result holds two cold entries with open, prepare and first-execution times, and warm statistics over the measured runs of both forks

#### Scenario: Worker count applied
- **WHEN** the runner runs with worker count 1
- **THEN** every worker opens the database with at most one native thread, and the result records worker count 1

### Requirement: Native runner verifies every result
After every execution, outside its timed window, the native runner SHALL read every row and value of the result and compute both result checksums. Every execution of a query in a worker SHALL match the cold execution's row count and order-insensitive checksum; otherwise the query SHALL be reported as `mismatch` with no statistics.

#### Scenario: Checksum vectors reproduced
- **WHEN** the native runner's checksum self-test runs over the committed checksum test vectors
- **THEN** it reproduces both checksums of every vector

#### Scenario: Unstable result
- **WHEN** one measured execution returns a different row count than the cold execution
- **THEN** the query is reported as `mismatch`, no statistic is reported for it, and the runner exits with code 1

### Requirement: Native runner result document
The native runner SHALL write a benchmark result document with `engine` set to `native`, the reported library version as engine version, mode `native` for every query, and every field that does not apply to native Ladybug set to null. The benchmark runner's document tests SHALL accept the document.

#### Scenario: Same schema as the Java runner
- **WHEN** a native run and a Java run of the same query file over the same database complete
- **THEN** both documents have the same schema identifier and the same top-level and per-query fields, and the native one has null JVM and code generation facts

#### Scenario: Comparable correctness
- **WHEN** a query runs natively and in Ladybug4j over the same database
- **THEN** the two documents report row count and order-insensitive checksum computed by the same definition

### Requirement: Native compatibility results
The dataset manifest SHALL record, for every workload query at scale `small`, the native row count, column types and both checksums captured with the released `liblbug` from the exact query text with 1 and 4 native threads, and whether the result order is fixed by the query. An offline check SHALL fail when a workload query has no capture or when the two thread counts disagree.

#### Scenario: Thread counts agree
- **WHEN** the capture runs a query with 1 and 4 native threads
- **THEN** both runs have the same row count and order-insensitive checksum, and the manifest records one capture for the query

#### Scenario: New query without capture
- **WHEN** a query is added to a workload query file and no capture is recorded for it
- **THEN** `check` fails naming the query and telling the user to run the capture command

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

### Requirement: Native runner memory facts
The native runner's result document and load result document SHALL record the peak resident set size of each worker process, and SHALL set every other memory fact of the benchmark result document to null.

#### Scenario: Native peak resident set
- **WHEN** a native run of one query completes
- **THEN** its result holds a peak resident set size greater than zero, and its heap allocation, GC, and native high-water facts are null

#### Scenario: Native load document
- **WHEN** a native load run completes
- **THEN** its document records the worker process's peak resident set size

### Requirement: Sparse edge-filter and AML queries
The class A workload SHALL also hold:
- edge filters on `Transfer.amount` keeping about 1 %, 0.1 % and 0.01 % of the edges at every scale;
- the 0.1 % filter on both edges of a two-hop `Transfer` chain;
- a `DECIMAL` fee and rate score above a threshold within a 7-day window.

Each SHALL have a control with the same pattern and no edge predicate. Its result shares SHALL be recorded in the dataset manifest.

#### Scenario: Shares match the plan
- **WHEN** the native results are captured at scale `small`
- **THEN** each sparse filter keeps between half and twice its planned share of the `Transfer` edges
