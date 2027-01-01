# benchmark/workloads Specification

## Purpose
Defines the registry of benchmark workloads: the pinned LDBC SNB corpus and dataset builds, the LSQB query set, the typed experiment, the fan-out ladder, the temporal transaction-graph workload, the LDBC-shaped query set and the scenario dataset, each with its generator or archive pins, its query files, and its native captures in the dataset manifest.

## Requirements

### Requirement: Pinned LDBC regression corpus
The canonical 30-query workload SHALL be vendored from one pinned `prrao87/graph-benchmark-ldbc` revision. The record SHALL contain every query ID, its exact text and checksum, the expected query ordering, the required syntax/operators/types, schema-generation inputs, and every local change. The corpus is a regression and profiling set, not an acceptance target. Changes MUST NOT modify vendored query text; any local change is recorded.

#### Scenario: Query corpus checksums match the record
- **WHEN** the workload corpus is validated
- **THEN** all 30 query files exist, each matches its recorded checksum, and the recorded ordering matches the canonical benchmark order

### Requirement: Dataset build rules
Every dataset build command (LDBC, temporal at a named scale, typed, fan-out) SHALL verify the pinned released `v0.22.1` `lbug_cli` and every pinned input, generated CSV pins included, before running it, end with `CHECKPOINT`, write only under the git-ignored build cache with no WAL or shadow file next to the database, write a build record with the database SHA-256 and the `lbug_cli` identity, carry a finite timeout, and SHALL NOT be part of `./gradlew check`.

#### Scenario: Built database is clean and local
- **WHEN** a build command completes, for example the temporal build at scale `small`
- **THEN** the database exists under the git-ignored build cache with no WAL or shadow file next to it, its build record holds the database SHA-256 and the `lbug_cli` identity, and `git status --porcelain` reports no change

#### Scenario: CSV pin mismatch
- **WHEN** a generated temporal `small` CSV file differs from its pin
- **THEN** the build fails naming the file before running `lbug_cli`, and no database is created

### Requirement: Pinned LDBC dataset builds
One command SHALL build an LDBC SNB Interactive v1 database at scale factor 0.1 by default, or 1 or 10 on request, from the LDBC Council `CsvBasic-StringDateFormatter` archive of that scale, using the vendored workload schema, COPY statements and secondary index statements. It SHALL verify the archive's size and SHA-256 and the binary's SHA-256 against the dataset manifest before extracting or running anything, and record the build time and database size in the build record.

#### Scenario: SF0.1 builds from pinned inputs
- **WHEN** the build command runs with the default scale on a machine with network access
- **THEN** it downloads the pinned SF0.1 archive and the pinned `lbug_cli` asset, verifies both SHA-256 values, and builds the database from the vendored workload schema, COPY statements, and secondary index statements

#### Scenario: Archive checksum mismatch or missing pin
- **WHEN** a downloaded archive's SHA-256 differs from the manifest, for example the SF10 archive `social_network-sf10-CsvBasic-StringDateFormatter.tar.zst`, or a scale's archive has no SHA-256 in the manifest
- **THEN** the command fails before extraction or download, naming the archive and both hashes or the scale and the missing pin, and no database file is created

### Requirement: LDBC native captures from exact query text
The manifest SHALL record the native result of every SF0.1 LDBC query, captured with the released `v0.22.1` `liblbug` from the exact bytes of each vendored query file on a database built by the pinned build command, rendered as the native value printer renders them. A query with `LIMIT` SHALL also have a companion captured without its `LIMIT`, recorded as a derived query with that edit stated.

#### Scenario: Companions of capped queries
- **WHEN** the manifest records a distinct query with `LIMIT 10` and no `ORDER BY`, and the `ORDER BY … LIMIT 1` queries
- **THEN** the distinct query has an uncapped companion captured from the same text without `LIMIT 10`, named in its entry; each ordered query has a full companion captured without `LIMIT 1` that keeps native row order and declares its order keys and directions

#### Scenario: Every SF0.1 query captured
- **WHEN** the manifest is read
- **THEN** it holds a native result for each of the 30 LDBC regression queries

### Requirement: LSQB query set and native results
A vendored LSQB query set SHALL hold the LSQB pattern-counting queries adapted to the schema of the pinned LSQB database, each with its upstream source, license and adaptation, its file SHA-256 pinned in the manifest. For each query the manifest SHALL record the native result captured with the released `liblbug` with 1 and 4 native threads, or the native error. An offline check SHALL fail when a query has no capture or the two thread counts disagree.

#### Scenario: Unsupported in Ladybug4j
- **WHEN** an LSQB query needs a feature Ladybug4j does not implement yet
- **THEN** the benchmark runner reports it as `unsupported` with its stable diagnostic, and the query stays in the set

#### Scenario: Captured query
- **WHEN** an LSQB query runs natively with 1 and 4 threads on the converted database, and another LSQB query file is added without a native capture
- **THEN** both runs of the first return the same count, recorded in the manifest; the offline check fails naming the second

### Requirement: Typed experiment dataset
A seeded generator SHALL produce the typed experiment dataset at scales `tiny`, `small`, `medium` and `large`: one node table with a column per supported type family plus nulled variants, and one relationship table with typed properties, built with the pinned `lbug_cli`. The manifest SHALL pin the generator parameters, the `tiny` and `small` CSV checksums, the native table counts of every scale, and each left-out type with its reason.

#### Scenario: Deterministic generation and counts
- **WHEN** the generator runs twice at scale `tiny`, and a scale is built
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's, and the built scale's native node and relationship counts equal the manifest's with no WAL or shadow file

#### Scenario: Type left out
- **WHEN** the native CSV reader at `v0.22.1` refuses a column type of the schema
- **THEN** the manifest records the type and the reason, and the generator and queries omit it

#### Scenario: Large scale
- **WHEN** the `large` scale is built
- **THEN** it has 50,000,000 nodes and 100,000,000 relationships, generated from the same seed and templates as the other scales

### Requirement: Typed experiment queries
The typed query files SHALL be generated from committed templates, one per scale, covering per included column scan, filter at 1 %, 10 % and 50 %, deep predicate, aggregate, group by, top-k, distinct, extend with an edge filter, and nested access, wherever native `v0.22.1` binds the shape for the type, with filter thresholds from the generator. The manifest SHALL pin each file's SHA-256, checked offline, and the committed files SHALL equal the generator's output.

#### Scenario: Known selectivity
- **WHEN** the `filter-10` query of the long string column runs on any scale
- **THEN** its count equals 10 % of the node count exactly, because that column starts with the zero-padded row ID; the numeric and temporal filters select their fraction of a uniform range

#### Scenario: Edited query file
- **WHEN** a generated typed or fan-out ladder query file is edited by hand, so it differs from the generator's output
- **THEN** the offline check fails naming the file and telling the user to run the query generation target

### Requirement: Typed data with one correct result
The typed generator SHALL NOT write a negative zero, and its group-by queries SHALL aggregate a `FLOAT` or `DOUBLE` column only with `min`, `max` or `count`, so every typed query has one correct result at every worker count. A generator self-test in `check` SHALL check both and that the committed query files equal the generator's output.

#### Scenario: One correct result
- **WHEN** the self-test generates scale `tiny` and lists the group-by queries of every scale
- **THEN** no `FLOAT` or `DOUBLE` field of either table and no element of the `DOUBLE` array is a negative zero, and each group-by query that aggregates a `FLOAT` or `DOUBLE` column uses only `min`, `max` and `count` for it

### Requirement: Fan-out ladder dataset and queries
A seeded generator SHALL produce the fan-out ladder: source nodes in six buckets of fixed out-degree 1, 4, 16, 64, 256 and 1,024, with 2^20 relationships per bucket carrying a typed property, and a target node table, built with the pinned `lbug_cli`. Template-generated query files SHALL hold per bucket a neighbour count, an edge-property sum, a 10 % edge filter and a two-hop count. The manifest SHALL pin generator parameters, CSV and query file checksums, and native counts.

#### Scenario: Exact out-degree
- **WHEN** the ladder is built
- **THEN** every source node of bucket `d` has exactly `d` outgoing relationships, and each bucket has 2^20 relationships

#### Scenario: Deterministic generation
- **WHEN** the generator runs twice
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's

### Requirement: Temporal hypothesis verdicts
The committed file `fixtures/native-v49/provenance/temporal-hypotheses-native-facts.md` SHALL record, each in its own `## H<n>` section, one verdict `confirmed` or `rejected` for each of the temporal hypotheses H1, H2 and H3, and the facts it rests on, each citing a source path and line range at `v0.22.1` or a native `EXPLAIN` capture of a workload query. An offline check in `check` SHALL fail when a hypothesis has no single verdict or its verdict cites nothing.

#### Scenario: Every hypothesis decided
- **WHEN** the offline check reads the provenance file
- **THEN** it finds exactly one verdict for each of H1, H2 and H3, and every verdict cites at least one source location or `EXPLAIN` capture

#### Scenario: Missing verdict
- **WHEN** the provenance file lacks a verdict for H2
- **THEN** `check` fails naming H2

### Requirement: Temporal hypothesis facts
The provenance file SHALL state, with source locations, a node's adjacency order in a CSR node group after `COPY` and after `CHECKPOINT`, and whether relationship property statistics or zone maps let the planner or scan skip edges; H1 SHALL be `confirmed` only if adjacency is not ordered by an edge property and no such statistic skips edges for a window predicate. It SHALL hold native `EXPLAIN` output, from the exact query text, of one class B and one class C query.

#### Scenario: Statistics prune edges
- **WHEN** the source at the tag shows that a scan skips relationship chunks by a per-chunk minimum and maximum of a property
- **THEN** H1 is recorded as `rejected`, and its class A queries stay in the workload as controls

#### Scenario: Class B and C plans recorded
- **WHEN** the provenance file is read
- **THEN** it holds the `EXPLAIN` output of a named class B query, naming the operator that evaluates the predicate over both edges relative to both extends, and of a named class C query, stating whether the path predicate over `rels(p)` runs after the recursive extend has produced every path up to the bound

### Requirement: Temporal dataset generator and scales
A stdlib-only generator SHALL write the temporal transaction graph's CSV files from a named scale and a seed with its own pseudo-random generator, so output is byte-identical for the same scale and seed on any Python version or platform. The manifest SHALL define scales `tiny`, `small`, `medium` and `large` with parameters and seed, and pin each `tiny` and `small` CSV file's SHA-256 and size. `check` SHALL regenerate `tiny` offline against its pins; `medium` and `large` are maintainer-built.

#### Scenario: Repeated generation
- **WHEN** the generator runs twice with the same scale and seed into two directories
- **THEN** every CSV file is byte-identical between the two directories

#### Scenario: Unknown scale
- **WHEN** the generator is asked for a scale that the dataset manifest does not define
- **THEN** it fails before writing any file, naming the scale and the defined scales

#### Scenario: Tiny scale checked in the gate
- **WHEN** `./gradlew check` runs in a fresh clone, and after a generator change alters one `tiny` CSV file
- **THEN** it regenerates the `tiny` CSV files into a temporary directory and compares them with their pins using no network, native binary or library, and after the change fails naming the file and both checksums

### Requirement: Temporal dataset schema and planted patterns
The dataset SHALL have node tables `Account` (`createdAt TIMESTAMP`), `Person`, `Company` and `Merchant`, keyed by `id INT64`, and relationship tables `Transfer` (`ts TIMESTAMP`, `amount DECIMAL(18,2)`, `currency STRING`, `channel STRING`), `Owns`, `SignedIn` (`ts TIMESTAMP`) and `Withdraw` (`ts TIMESTAMP`, `amount DECIMAL(18,2)`), with committed, pinned DDL and `COPY` files. `Transfer` out-degrees SHALL be heavy-tailed with parallel edges; planted patterns SHALL be counted in the manifest.

#### Scenario: Built schema
- **WHEN** a temporal database is built at any scale
- **THEN** its catalog holds those node and relationship tables, and every property named above has the stated type

#### Scenario: Planted patterns found natively
- **WHEN** the native compatibility results of a scale are captured
- **THEN** the generator planted fan-in bursts, fan-out bursts, relay chains with increasing timestamps, amounts just below a reporting threshold, and cycles within a time window, and every class B and class C query that targets a planted pattern returns at least as many matches as the manifest counts for that pattern at that scale

#### Scenario: Parallel edges present
- **WHEN** the native table facts of a scale are captured
- **THEN** the maximum number of `Transfer` edges between one ordered account pair is at least 10

### Requirement: Temporal query files
The temporal workload SHALL be committed `.cypher` files listed in benchmark runner query files. Every query SHALL be accepted by native `v0.22.1`, use literals instead of parameters, and return only columns whose result checksum is defined and exact, never `FLOAT` or `DOUBLE` columns. The manifest SHALL pin each query file's SHA-256.

#### Scenario: Native accepts every query
- **WHEN** the native results are captured at scale `tiny`, and a captured query's result has a `DOUBLE` column
- **THEN** every workload query prepares and runs without error, and the floating query's capture fails naming the query and the column

### Requirement: Temporal query classes and controls
The workload SHALL hold class A (window, threshold, `date_trunc`, velocity and `CASE` predicates on edge properties), class B (predicates relating two edges of one pattern: relay pairs and fan-in within a window), and class C (paths of length bound 2, 3 and 4 with increasing timestamps and a total window, each in existence, counting and endpoint form). Every class A, B and C query SHALL name a control with the same pattern and no temporal predicate.

#### Scenario: Class C grid
- **WHEN** the class C query file is read
- **THEN** it holds one query for each combination of length bound 2, 3 and 4 with existence, counting and endpoint form

#### Scenario: Every query has its control
- **WHEN** the offline check reads the query files
- **THEN** every class A, B and C query names a control query that exists in the workload, and no control names a control

### Requirement: Sparse edge-filter and AML queries
Class A SHALL also hold edge filters on `Transfer.amount` keeping about 1 %, 0.1 % and 0.01 % of the edges at every scale, the 0.1 % filter on both edges of a two-hop `Transfer` chain, and a `DECIMAL` fee and rate score above a threshold within a 7-day window. Each SHALL have a control with the same pattern and no edge predicate, and its result shares SHALL be recorded in the manifest.

#### Scenario: Shares match the plan
- **WHEN** the native results are captured at scale `small`
- **THEN** each sparse filter keeps between half and twice its planned share of the `Transfer` edges

### Requirement: Temporal native results
The manifest SHALL record, for every temporal query at scale `small`, the native row count, column types and both result checksums captured with the released `liblbug` from the exact query text with 1 and 4 native threads, and whether the query fixes the result order. An offline check SHALL fail when a query has no capture or the two thread counts disagree.

#### Scenario: Thread counts agree
- **WHEN** the capture runs a query with 1 and 4 native threads, and a query is added to a workload query file with no capture recorded
- **THEN** both runs have the same row count and order-insensitive checksum and the manifest records one capture; for the new query `check` fails naming it and telling the user to run the capture command

### Requirement: Native load threads per query
In native load mode, a threads-per-query limit SHALL cap every client connection's native threads per execution while the database keeps the given native thread count, and the document SHALL record both. Outside load mode the native runner SHALL refuse the limit with code 2.

#### Scenario: Threads per query
- **WHEN** a native load run is started with 7 threads and at most 1 thread per query, and the native runner is started with the limit and no client count
- **THEN** the load database opens with 7 native threads, every client connection is limited to 1 thread per execution, and the document records both; without a client count the runner exits with code 2 naming the option, and no worker starts

### Requirement: LDBC-shaped query set
The workload `benchmark/harness/workload/ldbc-shapes` SHALL hold query texts in the shape of LDBC SNB Interactive complex reads (names `ic<nn>-…`) and LDBC BI reads (names `bi<nn>-…`) over the pinned LDBC schema, a query file listing them, a parameter file with one value set per built LDBC dataset, and the picker that writes it. The dataset manifest SHALL pin every file of the set, and the offline check in `check` SHALL fail on a changed file.

#### Scenario: Changed text
- **WHEN** a query text of the set changes and its pin does not
- **THEN** the offline check fails naming the set's changed files

### Requirement: LDBC-shaped parameters
Every `{{name}}` placeholder of every LDBC-shaped text SHALL have a value for every dataset of the parameter file, checked offline in `check`. The picker SHALL choose values by one rule at every scale, read natively: `person` is the person with the 100th-highest `knows` degree and `person2` the one with the 1,000th (ties by ID), `firstName` the most frequent first name (ties by name).

#### Scenario: Placeholder without a value
- **WHEN** a query text gains the placeholder `{{tag}}` and the parameter file has no `tag` for `ldbc-snb-sf1`
- **THEN** the offline check fails naming the query and the dataset

#### Scenario: Same rule at every scale
- **WHEN** the picker runs on `ldbc-snb-sf1` and on `ldbc-snb-sf10`
- **THEN** each dataset's `person` is its own person with the 100th-highest `knows` degree

### Requirement: Scenario dataset
A seeded, stdlib-only generator (`benchmark/harness/scenario/generate.py`) SHALL produce the scenario dataset at scales `small` (100,000 accounts, hubs of 25,000 transfers) and `medium` (2,000,000 accounts, hubs of 250,000 transfers): an `Account` node table with typed columns and a `Transfer` relationship table, where accounts 0-15 are hubs, every other account sends 1 to 15 transfers, and `Transfer.u` is uniform over [0, 1,000,000). No floating-point value SHALL reach an output byte.

#### Scenario: Deterministic generation
- **WHEN** the generator writes the `small` scale twice
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's

### Requirement: Scenario queries
The generator SHALL write the scenario query file and, beside it, the mechanism each query stresses: a hub sparse-filter ladder (selectivity 10^-4 to 10^-1, predicate depth 1, 4 and 16, selective conjunct last), edge and node arithmetic, boolean logic, string predicates, late materialization, top-k after an extend, groupings and a two-hop relay. The offline check in `check` SHALL fail when the query file differs from a regeneration.

#### Scenario: Depth ladder keeps the selectivity
- **WHEN** the hub queries of selectivity 10^-3 run at depths 1, 4 and 16
- **THEN** they return the same count and sum, since every conjunct before the selective one is true for every transfer

### Requirement: Scenario pins
The dataset manifest SHALL pin the scenario generator, query file and mechanism list, the seed and scales, and the CSV checksums of the `small` scale; a built database SHALL have the native table counts the generator reported.

#### Scenario: Count mismatch
- **WHEN** a `medium` build's native `Transfer` count differs from the generator's
- **THEN** the build fails naming both counts

### Requirement: Compute query set and native results
The workload `benchmark/harness/workload/compute` SHALL hold CPU-bound expression queries for code-generation gates, written by a stdlib-only generator: a query file on `ldbc-snb-sf1` (boolean logic, arithmetic, transcendental and date-part functions, a regular expression, sparse time windows inside joins, a selective extend, and `-ctl` controls without a string result), a query file on `types-small` (a filter over one sum of 8 to 48 fallible terms and fused sums of 14 and 16 terms), and the mechanism each query stresses. Every query SHALL return the same result with 1 and 4 native threads and in Ladybug4j at any worker count; a query whose result depends on the order of a parallel floating-point sum, or on a semantic where Ladybug4j departs from native by specification, is written in a form that both give alike. The manifest SHALL pin the files and record each query's native result with 1 and 4 threads, captured with the released `liblbug`; the offline check in `check` SHALL fail on a file that differs from a regeneration or from its pin, a query without a capture or captured from another text, and captures that disagree between thread counts. Committed matrix plans SHALL run both query files with native and Ladybug4j interpreted, eager and adaptive cells at 1 and 8 workers.

#### Scenario: A query edited without a capture
- **WHEN** the text of `m1-math-filter` changes in the generator and the query file is regenerated, but no capture is taken
- **THEN** the offline check fails naming the changed pins and saying that `m1-math-filter` was captured from another text

#### Scenario: A parallel double sum
- **WHEN** a compute query sums `sqrt` of a column and runs natively with 1 and 4 threads
- **THEN** both captures are equal, because the query rounds the sum to one decimal

#### Scenario: Day of week across numberings
- **WHEN** `ts2-date-week` runs natively (Sunday 0) and in Ladybug4j (Sunday 1)
- **THEN** both return the same rows, since the query uses only comparisons and differences of two days of the week
