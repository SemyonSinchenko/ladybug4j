# Spec Delta

## MODIFIED Requirements

### Requirement: Physical mapping of optimized plans
The physical mapper SHALL translate every operator of an optimized logical plan to a native `v0.22.1` physical operator counterpart, rooted at a result collector sink. Mapping SHALL be deterministic and SHALL allocate no native memory. A mapped plan is immutable and SHALL be executable more than once.

#### Scenario: Root sink added
- **WHEN** an optimized plan whose root is not a sink is mapped
- **THEN** the physical plan's root is a result collector over the plan's output expressions

#### Scenario: Deterministic mapping
- **WHEN** the same optimized plan is mapped twice
- **THEN** both physical plans have identical operator IDs, operator kinds, pipeline structure, and rendered explanation

#### Scenario: Repeated execution
- **WHEN** one mapped plan is executed twice against the same snapshot
- **THEN** both executions produce equal results and neither observes state left by the other

### Requirement: LDBC regression fragment equivalence
Every maximal fragment of the optimized LDBC regression plans that contains no deferred operator, rooted by a result collector, SHALL execute through mapped pipelines with scalar evaluators. Its results SHALL equal the row reference interpreter over the same fixture database. Hash-join-free whole benchmark-shaped queries SHALL also equal captured native `v0.22.1` results.

#### Scenario: Fragment equals reference
- **WHEN** each benchmark fragment is executed with one and with several workers
- **THEN** its result multiset equals the reference interpreter's result

#### Scenario: Native oracle equality
- **WHEN** each fixed hash-join-free query in the native pipeline fixture is executed
- **THEN** its result multiset equals the captured native result

### Requirement: Aggregate native oracle
A fixed set of aggregate queries SHALL have results captured from native `v0.22.1` in the pipeline fixture. It SHALL contain the runnable LDBC aggregate shapes and grouped, ungrouped, empty-input, and multi-function cases. Each SHALL execute with one and with several workers, and its result multiset SHALL equal the captured result.

#### Scenario: Aggregate oracle equality
- **WHEN** each aggregate oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: LDBC aggregate shapes run
- **WHEN** the LDBC regression queries 12–16, 18, 20, and 21–29 are prepared against the benchmark fixture database
- **THEN** none fails with an aggregate diagnostic

### Requirement: Distinct native oracle
A fixed set of distinct queries SHALL have results captured from native `v0.22.1` in the pipeline fixture. It SHALL contain the LDBC distinct shapes and single-key, multi-key, factorized, over-aggregate, empty-input, and capped cases. Each SHALL run with one and several workers. An uncapped result multiset SHALL equal the captured one. A capped result SHALL have the captured row count, distinct rows, all in its uncapped query's result.

#### Scenario: Distinct oracle equality
- **WHEN** each uncapped distinct oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: Capped distinct oracle
- **WHEN** each capped distinct oracle query is executed with one and with four workers
- **THEN** its result has the captured native row count, its rows are pairwise distinct, and each row is in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC distinct shapes run
- **WHEN** the LDBC regression queries 5, 7, 8, and 10 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result equals its captured native result under the rules above

### Requirement: Order-by native oracle
A fixed set of ordered queries SHALL have results captured from native `v0.22.1` in the pipeline fixture, with native row order kept. It SHALL contain the LDBC ordered shapes and full-sort, top-k, mixed-direction, nullable-key, string-key, factorized, over-aggregate, and window cases. Each SHALL run with one and several workers, and each result SHALL match its capture under the tie contract.

#### Scenario: Ordered oracle under the tie contract
- **WHEN** each ordered oracle query is executed with one and with four workers
- **THEN** its rows are in a valid order of the query's keys, and its sequence of key tuples, and its multiset of rows within each tied run not cut by the window, equal the captured native result

#### Scenario: Window cut through a tie
- **WHEN** an oracle query's window ends inside a tied run
- **THEN** the rows taken from that run are a subset of that run's rows in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC ordered shapes run
- **WHEN** the LDBC regression queries 11, 17, and 19 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result matches its captured native result under the rules above

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan and empty result;
- regular accumulate with flat columns;
- inner hash join on node internal-ID keys, as a build sink and a probe operator;
- primary-key lookup join, resolving the outer row's node internal ID directly to its offset, without an index probe, once per flat outer row;
- semi masker;
- hash aggregate and simple aggregate, each as a sink and a result scan source;
- distinct, as a hash-aggregate sink without aggregates and its result scan source;
- order-by and top-k, each as a sink and a result scan source;
- the result collector.

#### Scenario: Benchmark streaming operators execute
- **WHEN** a plan built only from implemented operators is executed against the benchmark fixture database
- **THEN** it returns the reference result

#### Scenario: Primary-key scan mode
- **WHEN** a primary-key scan executes
- **THEN** it emits at most one row and reports whether the lookup used the native or the rebuilt index

#### Scenario: Hash join with SIP executes
- **WHEN** a plan of scans, extends, filters, an ID-keyed inner hash join, and a semi masker is executed against the benchmark fixture database
- **THEN** it returns the reference result

#### Scenario: Aggregates execute
- **WHEN** a grouped and an ungrouped aggregate plan are executed against the benchmark fixture database
- **THEN** each returns the reference result

#### Scenario: Distinct executes
- **WHEN** a distinct plan, and a distinct over a grouped aggregate, are executed against the benchmark fixture database
- **THEN** each returns the reference result

#### Scenario: Ordered plans execute
- **WHEN** a full-sort plan, a top-k plan, and a top-k over a grouped aggregate are executed against the benchmark fixture database
- **THEN** each returns the reference result under the order-by tie contract

#### Scenario: Lookup join executes
- **WHEN** a plan whose chosen join is a primary-key lookup join is executed against the benchmark fixture database, including outer rows whose internal-ID key is null, names another table, lies past the committed row count, or names a deleted row
- **THEN** it returns the reference result, those outer rows produce no output, no primary-key index is probed whatever the index mode, and its work counters show one lookup per flat outer row
