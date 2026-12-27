# test-policy Specification

## Purpose

Defines how Ladybug4j tests are organized and measured: test tiers and the bounded native compatibility
suite, native fixture and oracle tooling, fixture-reading rules, in-memory test sources, allocation
measurement, concurrency and timeout test rules, and the bounds on test tasks.

## Requirements

### Requirement: Native fixture and oracle tooling
The repository SHALL provide opt-in tooling that obtains or builds the pinned Ladybug tag `v0.22.1`, verifies the tag and reported version, creates clean checkpointed databases and WAL fixtures, records compiler, ABI, page, vector, and storage metadata, and runs recorded fixture/query scripts against the native database to capture expectations. Native binaries are test/oracle tools only and MUST NOT become Java runtime dependencies; `check` MUST NOT invoke the runner.

#### Scenario: Fixture database identity is verified
- **WHEN** the fixture tooling builds or obtains the native database generator
- **THEN** it verifies the checkout or release is exactly tag `v0.22.1` and fails otherwise

#### Scenario: Fixtures are reproducible
- **WHEN** the fixture tooling runs twice from the same inputs on the same platform
- **THEN** it produces identical schema and oracle-visible content, records all generator metadata, and checksum-pins every committed database and WAL artifact
- **AND** it records the expected raw-byte difference caused by the random database UUID that Ladybug `v0.22.1` writes, rather than claiming byte-identical generation

#### Scenario: Oracle output captures result shape and order
- **WHEN** the runner executes a recorded query against a fixture database
- **THEN** its machine-readable output lists the result schema, every value with null markers, any error, and the result ordering, committed as captured expectations for the format, storage, and compatibility-suite tests

### Requirement: Permanent compatibility suite areas
Tests asserting native-captured values SHALL belong to one named area of a bounded permanent suite: format and primitive serialization, WAL inspection, codecs, node columns, CSR, indexes, catalog, a bounded end-to-end query set, the query execution oracle area, and the semantic oracle area. A new test outside these areas that needs a database only for input data SHALL use the in-memory test sources and read no native fixture.

#### Scenario: Suite membership is explicit
- **WHEN** a test class asserts native-captured expected values
- **THEN** it belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Input-only data comes from in-memory sources
- **WHEN** a new unit or golden test class needs a database only to obtain input data
- **THEN** it builds that database from the in-memory test sources and reads no native fixture

### Requirement: Query execution oracle corpus
The query execution oracle area SHALL hold native-captured results of whole queries: the pipeline fixture's captures, listed in `fixtures/native-v49/pipeline/pipeline-fixture-manifest.json` (`oracle.results`), and the graph-values fixture's, listed in `fixtures/native-v49/csr-scan/graph-values-db/queries.json` (`captures`), ordered captures keeping native row order. A new capture SHALL cover a shape whose native result is the open question.

#### Scenario: Every listed capture runs
- **WHEN** the oracle tests run every capture listed in the two manifests (scans, lookups, hash joins with semi masks, aggregates, distinct, order-by, recursive extends, graph and path values, WITH, optional-match and subquery shapes) with 1 and 4 workers (1 and 3 through `Connection` for the graph-values captures), recursive ones in every execution mode
- **THEN** each compares Ladybug4j's rows, nulls, and order where the query defines one with the capture, as a multiset where the capture's order is not total, and no LDBC aggregate shape fails to prepare with an aggregate diagnostic

#### Scenario: Capped and windowed captures
- **WHEN** a capped distinct capture and an ordered capture whose window cuts a tied run are compared
- **THEN** the capped result has the captured row count and pairwise distinct rows, each in the uncapped companion; the ordered result is in a valid order of the query's keys, its key-tuple sequence and its rows within each uncut tied run equal the capture, and rows from a cut tied run are a subset of that run in the full companion

#### Scenario: Beyond-native captures
- **WHEN** the acyclic recursive count, the `path-likes-acyclic` capture, and the property-correlated and null-correlated subquery captures run
- **THEN** the acyclic results are exactly the captured walks whose `is_acyclic(p)` is true, per graph/recursive-runtime "GQL path semantics at enumeration"; the property-correlated capture returns native's rows through a value-keyed mark join; and each null-extended row of the null-correlated capture gets `false` and `0`

#### Scenario: Mapped fragments equal the reference interpreter
- **WHEN** every maximal fragment of the optimized LDBC regression plans that contains no unmapped operator, hash-join and semi-masker fragments included, runs through mapped pipelines with scalar evaluators with one and with four workers
- **THEN** each fragment's result multiset equals the row reference interpreter's over the same fixture database

#### Scenario: Unwind area
- **WHEN** native's `unwind.test` cases run with 1 and 3 workers: literal, string, and nested lists, expressions over the alias, a WITH filter, two nested unwinds, lists over node properties, a carried list, `WITH DISTINCT` after an unwind, and `range(1, 5000)`
- **THEN** each returns the captured native rows

#### Scenario: Arrow export schemas and value text
- **WHEN** the oracle corpus is regenerated, capturing the Arrow schemas `liblbug` exports for node, relationship and path columns and native `v0.22.1` `-m csv` output for node, relationship, path, timestamp (including `TIMESTAMP_TZ`, `TIMESTAMP_NS`, BC years) and `INTERVAL` values
- **THEN** main/arrow-export "Graph value type mapping" compares the schemas by child names, order and formats other than STRING width, and the python/cli CSV output and python/embedding "Value text rendering" equal the captured text

#### Scenario: Benchmark workload captures
- **WHEN** the dataset manifest's native captures are read
- **THEN** the LDBC SF0.1 queries (with uncapped or full companions for `LIMIT` queries), every LSQB query, and every temporal query at scale `small` have a native result captured with the released `v0.22.1` `liblbug` from the exact query text, LSQB and temporal with 1 and 4 native threads that agree, as `benchmark/workloads` specifies

### Requirement: Open-question categories of the semantic oracle area
The semantic oracle area (parser, binder, function, expression, planner, optimizer facts) SHALL admit native-captured assertions only in the categories: error outcome, never exact wording; null, NaN, signed-zero, and ID ordering; overflow and type-bound casts; input and value text; bit-exact floating results; native index-probe hashes; native defaults; native outcomes beside a `beyond-native` divergence. Other expectations SHALL be hand-checked in the test source.

#### Scenario: Plain truth table is hand-checked
- **WHEN** a test asserts results that follow from the specification without a native question, such as the three-valued truth table of `AND` or `IS NULL` over ordinary values
- **THEN** its expected values are written in the test source, and the test reads no native fixture for them

#### Scenario: Native edge outcome stays captured
- **WHEN** a test asserts the result or error outcome of an operation at a type bound, at a NaN or signed zero, or on input text native accepts or rejects
- **THEN** it may read the native-captured expectation, its exception entry names the matching category, and for an error it asserts whether the input fails, the error category, and the facts named, not the exact native wording

#### Scenario: Native default stays captured
- **WHEN** a test pins a native default such as a cardinality estimate, a recorded native plan, or a pass order
- **THEN** it may read the native capture under the native-default category, and a change that departs from the default updates the test in that change

### Requirement: Semantic module tests read no native fixtures
Test and test-fixture classes of the binder, planner, optimizer, expression, function, codegen, and processor subprojects SHALL NOT read native fixture files, except classes on a committed exception list whose entries state the native fact needed and name one open-question category. A check run by `check` SHALL enforce this.

#### Scenario: New semantic test reads a native fixture
- **WHEN** a test or test-fixture class in one of those subprojects references a file under the native fixture tree and is not on the exception list
- **THEN** `check` fails and names the class and the fixture path

#### Scenario: Exception list is explicit
- **WHEN** the check runs on the committed tree
- **THEN** it reports each excepted class with its stated reason and category, and fails if an excepted class no longer references a native fixture

#### Scenario: Entry without an open-question category
- **WHEN** an exception entry names no category, or a category that is not one of the semantic oracle area's open-question categories
- **THEN** `check` fails and names the entry

### Requirement: Main module tests read native fixtures only for the compatibility suite or a storage reason
`main` test classes SHALL NOT read native fixture files, directly or through a shared test helper, except classes on a committed list whose entries name either a permanent-suite area and the native fact asserted, or a storage reason: real pages, the database or client API over a real file, an on-disk native index, or native decode inside a measured path. Data volume alone is not a storage reason. A check run by `check` SHALL enforce this.

#### Scenario: New main test reads a native fixture
- **WHEN** a `main` test class references a file under the native fixture tree, or calls a test helper that opens one, and is not on the list
- **THEN** `check` fails and names the class and the fixture path or helper

#### Scenario: Listed main reader names its area or reason
- **WHEN** the check runs on the committed tree
- **THEN** it reports each listed `main` class with its area or storage reason, fails on an entry that names neither a permanent-suite area nor a storage reason, and fails if a listed class no longer reads a native fixture

#### Scenario: Helper reach is visible
- **WHEN** a shared `main` test helper offers both native-fixture access and fixture-free utilities
- **THEN** the native-fixture access is reachable only through names the check recognizes, so a class that uses only the fixture-free utilities is not counted as a reader

#### Scenario: Volume comes from in-memory sources
- **WHEN** a `main` test needs many rows or edges only to reach a size-dependent behaviour, such as the adaptive switch to generated stages, and asserts no page, file, or native-index fact
- **THEN** it builds that volume from the in-memory test sources and is not on the list

### Requirement: In-memory test sources
The repository SHALL provide test-only in-memory node and relationship table sources: catalog entries built in code, node columns from Java values with nulls, adjacency from edge lists. Consumers SHALL reach them through the same table, scan, adjacency, and primary-key contracts that native-backed tables serve, with no operator branching on the source. They SHALL never write native-format bytes and SHALL stay off every production classpath.

#### Scenario: Unit test states its data inline
- **WHEN** a unit test declares a node table with typed properties and a primary key, a few rows with nulls, a relationship table between two node tables, and its edges as source/destination pairs with properties
- **THEN** the test obtains a catalog snapshot and opened tables over that data without opening or creating any file that holds database content

#### Scenario: Same operators run over both sources
- **WHEN** a physical plan with a node scan, an extend, and a primary-key lookup is mapped and executed over in-memory tables
- **THEN** the plan uses the same scan, extend, and lookup operators that execute over native-backed tables, and no operator branches on which source it reads

#### Scenario: Sources stay off the production classpath
- **WHEN** the distributable jar and the runtime classpath of every subproject are inspected
- **THEN** neither contains an in-memory test source class

### Requirement: In-memory source build validation
Building an in-memory source SHALL fail deterministically, before any table is published, on input the native read path cannot hold: a property type the native read path does not support, a column whose row count differs from its table, a null or duplicate primary key, a value that does not fit its declared type, or an edge whose endpoint is not a row of the declared node table.

#### Scenario: Unsupported property type
- **WHEN** a test declares a property of a type that the native node scan does not decode
- **THEN** the build fails with a message naming the table, the property, and the type

#### Scenario: Dangling edge
- **WHEN** an edge names a destination offset beyond the destination node table's rows, or a deleted destination row
- **THEN** the build fails with a message naming the relationship table and the edge's position in its list

#### Scenario: Duplicate primary key
- **WHEN** two rows of a node table carry the same primary-key value, or one carries a null primary key
- **THEN** the build fails with a message naming the table and both row offsets, or the null row's offset

### Requirement: In-memory node scan and lookup conformance
For the same logical rows, an in-memory node table SHALL produce the native node table's scan output (vector layouts, rows per batch, internal IDs, values, validity, string bytes, offsets skipped for deleted and semi-masked rows); pushed predicates MAY prune nothing. With a primary key it SHALL answer lookups with the visible row offset, or no row for a miss or deleted row, disclosing its index as built in this process; without a primary-key index it SHALL disclose a scan fallback.

#### Scenario: Node scan matches native scan of the same data
- **WHEN** the compatibility test builds an in-memory table from the native-captured rows of a committed node-scan fixture, including nulls, strings, dates, booleans, a tail batch, and deleted rows, and scans both tables with the same projected columns, ranges, and semi mask
- **THEN** every output batch of the in-memory scan equals the native batch in row count, internal IDs, values, validity bits, and string bytes

#### Scenario: Pushed predicate without pruning
- **WHEN** a node scan over an in-memory table receives pushed column predicates
- **THEN** it returns every visible, unmasked row of the range, and a filter applying the same predicates above the scan yields the same rows as over the native table

#### Scenario: Lookups match native lookups
- **WHEN** the compatibility test looks up every primary key of the node-scan fixture, keys absent from it, and keys of deleted rows in both tables, and a plan over the in-memory table uses its primary-key index
- **THEN** both tables return the same offset or the same miss for every key, and the index descriptor reports an index rebuilt in this process, never a native index

### Requirement: In-memory adjacency conformance
For the same logical edges, an in-memory relationship table SHALL produce the extend output of the native relationship table in every stored direction: neighbor IDs, relationship IDs, properties, served parent positions, prefix offsets, rows per output batch, and the end-of-input signal. Degree and count helpers SHALL return the native values, and deleted edges SHALL be skipped as in the native table.

#### Scenario: Extend matches native adjacency of the same data
- **WHEN** the compatibility test builds an in-memory relationship table from the native-captured adjacency lists and relationship IDs of a committed CSR fixture with deleted edges and both stored directions, and extends both tables from the same bound batches
- **THEN** every output batch of the in-memory extend equals the native batch, and degree and count queries return equal values for every bound node

#### Scenario: Direction not stored
- **WHEN** an extend requests a direction that the relationship table's catalog entry does not store
- **THEN** the in-memory table fails with the same unsupported-feature diagnostic as the native table

### Requirement: Catalog entries built in code
A catalog built in code for a schema SHALL equal, in every field the binder, planner, and storage read, the catalog native Ladybug writes for the same DDL: table IDs, property IDs, column IDs, full logical types, default expressions, primary key, relationship endpoints, multiplicities, stored directions, and the order in which the table set stores its entries.

#### Scenario: Built catalog matches native catalog
- **WHEN** the compatibility test builds in code the schema of a committed node-scan fixture and a committed CSR fixture and reads the native catalog of each fixture
- **THEN** the entries agree on table and property names, table IDs, property and column IDs, logical types, primary keys, relationship endpoints, multiplicities, and stored directions

#### Scenario: Shared test schemas match their native catalogs
- **WHEN** the compatibility test builds in code every shared test schema that binder, planner, optimizer, or `main` tests bind against in place of a native catalog fixture (the benchmark schema and each type-family schema) and reads the native schema-only catalog of the same DDL
- **THEN** the entries agree on every listed field, including the full logical type of every property (decimal precision and scale, list element types, struct fields, map key and value types, union members), the `NEXTVAL` default of a SERIAL property, and the stored entry order

### Requirement: In-memory statistics and allocation
Tests SHALL be able to derive exact planner statistics from in-memory tables (row counts, distinct counts and value ranges per column, per-direction relationship counts, active bound nodes, maximum degree), which the optimizer receives as measured, never heuristic. Steady-state batches of an in-memory node scan or extend SHALL allocate no Java object per row, value, or edge, so allocation tests of operators over them measure the operator.

#### Scenario: Statistics are exact
- **WHEN** statistics are derived for an in-memory table with 5 rows, 3 distinct non-null values in a column, and a relationship whose largest adjacency list has 4 edges
- **THEN** the statistics report 5 rows, 3 distinct values, and a maximum degree of 4, and none of them is marked heuristic

#### Scenario: Scan allocation is per batch only
- **WHEN** an allocation test drains a warmed in-memory node scan and an in-memory extend over several full batches under the steady-state allocation measurement
- **THEN** the allocated bytes stay within the steady-state batch budget and do not grow with the number of rows or edges

### Requirement: Steady-state allocation measurement
An allocation-budget test SHALL, after a fixed warm-up, run rounds over two sizes (such as `n` and `2n` calls, batches, rows or bound nodes), take the growth of the thread's allocated heap bytes between them, subtract a tolerance of four 64-byte objects, and divide by the extra units. It SHALL run at most a fixed number of rounds, stop at the first meeting the budget, use no wall-clock cap, assert the smallest value, and report every round on failure. Budgets SHALL NOT be raised to absorb noise.

#### Scenario: Warm-up and stray allocation pass
- **WHEN** the measured code allocates only until it is compiled, or two small objects once in every 2,000 calls afterwards
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Steady allocation is caught
- **WHEN** the measured code allocates 32 bytes on every call after it is compiled, or one 16-byte object on every eighth call
- **THEN** an allocation-budget test with a budget of 0 bytes fails and reports each round's per-call value

#### Scenario: No wall-clock cap, worker threads counted
- **WHEN** an allocation-budget test runs on a slow or loaded machine, or its budget applies to work on scheduler worker threads
- **THEN** it measures the same warm-up and at most the same number of rounds as on a fast one, its outcome does not depend on elapsed time, and the worker threads' allocation is counted

### Requirement: Allocation tests run serially after the module tests
Every test that asserts an allocation budget SHALL carry the JUnit tag `allocation`, which each module's `test` task excludes. A dedicated `allocationTest` task per module SHALL run the tagged tests with the classpath, JVM arguments, system properties, and inputs of the module's `test` task, after that task, one test JVM at a time across the build. `slowCheck` SHALL depend on every `allocationTest` task, and the `Makefile` SHALL provide `make allocation-test`.

#### Scenario: Serial after the module tests and part of the gate
- **WHEN** `slowCheck` runs with parallel project execution and an allocation-budget test fails
- **THEN** no module `test` task runs a test tagged `allocation`, each `allocationTest` task starts after its module's `test` task with no two running at once, and `slowCheck` fails

### Requirement: Repeated test runs
The build SHALL provide a per-module task that runs one selected test class, optionally one method, a given number of times, each repetition in a fresh JVM with the module's test classpath and JVM options, several at once to load the machine, each under a timeout. It SHALL report every failed repetition and fail if any did. `check`, `build`, `test`, and `integrationTest` SHALL NOT depend on it.

#### Scenario: Every repetition is reported
- **WHEN** a test class that fails in 3 of 50 repetitions is run with a repeat count of 50
- **THEN** the task runs 50 repetitions in fresh JVMs, names the 3 failed repetitions with their first failure, and fails

#### Scenario: Missing or invalid selection
- **WHEN** the task is run without a test class, with a repeat count below 1, or with a class the module does not contain
- **THEN** it fails before starting any JVM with a message naming the expected properties

#### Scenario: Hung repetition
- **WHEN** a repetition does not finish within its timeout
- **THEN** that JVM is killed, the repetition is reported as timed out, the remaining repetitions still run, and no task graph of `check`, `build`, `test`, or `integrationTest` contains a repeated-run task

### Requirement: Forced interleavings in concurrency and allocation tests
A test that checks cancellation, scheduling, memory budgets, eviction, or an allocation budget SHALL pass 50 consecutive repetitions of the repeated-run command under parallel load. It SHALL force any interleaving it asserts on through a test hook or latch, SHALL NOT assert an ordering the specification does not promise, and SHALL accept every outcome the specification allows for a race.

#### Scenario: Interleaving forced, not hoped for
- **WHEN** a test asserts that a specific race window was exercised, or a race may end in either of two outcomes the specification allows
- **THEN** it reaches that window through a hook or latch on every run, not by polling, and it accepts both outcomes unless it forces one through a hook or latch

#### Scenario: Repeated under load
- **WHEN** a concurrency, memory-budget, eviction, or allocation test is run with a repeat count of 50 while the machine runs a full parallel `check`
- **THEN** all 50 repetitions pass

### Requirement: Timeouts in tests
A test of a timeout SHALL drive the timeout through a clock injected into the code under test where that code can take one, and SHALL NOT assert that the timeout fired no earlier or no later than a wall-clock window. Every Gradle `Test` task SHALL carry a finite timeout, by default twenty minutes unless the module sets its own, and SHALL fail when it exceeds it.

#### Scenario: Timeout without a wall-clock window
- **WHEN** a test checks that a bounded wait gives up after its configured timeout
- **THEN** it advances the injected clock past the timeout and asserts the outcome, with no assertion on elapsed wall-clock time

#### Scenario: Every test task is bounded
- **WHEN** the task graph of `check` is computed
- **THEN** every `Test` task in it has a finite timeout

### Requirement: Garbage-collection checks outside the gates
A test whose assertion needs the garbage collector to clear a reference SHALL carry the JUnit tag `gc` and SHALL run only in the module's `gcTest` task, which `check`, `build`, `test`, and `integrationTest` do not reach. The behaviour it covers SHALL also have a structural test in `check` asserting the reference is no longer held.

#### Scenario: Not part of the gates
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it contains no `gcTest` task and runs no test tagged `gc`

### Requirement: Relational query suites run across workers and execution modes
The unit suites of WITH (multi-part), optional-match, and subquery queries SHALL run over in-memory sources with 1 and 3 workers, in interpreted, eager, and adaptive execution, and each result SHALL equal its hand-derived expectation, compared as a multiset where the query's order is not total.

#### Scenario: Mode and worker matrix
- **WHEN** the WITH, optional-match, and subquery unit suites run
- **THEN** every query runs in all six combinations of 1 or 3 workers and interpreted, eager, or adaptive execution, and each result equals its hand-derived expectation

### Requirement: Fast and full test gates
Tests whose cost comes from volume or repetition, such as seeded differential suites, spill-volume suites and JIT-stability child JVMs, SHALL carry the JUnit tag `slow`, which each module's `test` task excludes; a `slowTest` task per module SHALL run them like `allocationTest` copies `test`. `slowCheck` SHALL run `check`, every `slowTest` and `allocationTest` task, and the pytest tests marked `slow`. `check` SHALL run none of them. The `Makefile` SHALL provide `make check` and `make slow-check`.

#### Scenario: Slow tests stay out of check
- **WHEN** the task graphs of `check` and `slowCheck` are computed
- **THEN** `check` contains no `slowTest`, `allocationTest` or slow pytest task, and `slowCheck` contains `check` and all of them

#### Scenario: A failing slow test fails the full gate
- **WHEN** a test tagged `slow` fails
- **THEN** `check` passes without running it and `slowCheck` fails naming it
