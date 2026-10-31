# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan and empty result;
- regular accumulate with flat columns;
- inner hash join on node internal-ID keys, as a build sink and a probe operator;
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

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, rel-table count, secondary-index scan, and accumulate with unflat columns SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Intersect plan rejected
- **WHEN** a plan containing an intersect is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Aggregate plan rejected
- **WHEN** a plan containing an ordered aggregate above an intersect, `MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) RETURN a.ID, COUNT(*) AS n ORDER BY n DESC LIMIT 3`, is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and no aggregate, distinct, or order-by diagnostic is reported

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

### Requirement: Result ordering
With one worker, a result SHALL list rows in source morsel order and batch order, across batches in hand-off order, and repeated runs SHALL produce the same order. With several workers, only the multiset of rows SHALL be guaranteed, unless an ordering operator in the plan declares an order. A result below an order-by SHALL list its rows in that order with any number of workers, across batches, the hand-off, and the Arrow stream.

#### Scenario: Single-worker determinism
- **WHEN** a plan without an ordering operator runs twice with one worker
- **THEN** both results list identical rows in identical order, in identical batches

#### Scenario: Order kept across batches and workers
- **WHEN** an ordered query whose result spans several batches runs with four workers and is read through the Arrow stream
- **THEN** the concatenated batches list the rows in a valid order of the query's keys

## ADDED Requirements

### Requirement: Order-by pipeline cut
An order-by SHALL end a child pipeline in its sink, and the parent pipeline's source SHALL be its result scan, which depends on that child pipeline and runs with one worker. An order-by with a limit SHALL map to the native top-k operators, and one without to the native order-by operators. The explanation SHALL name them and show the native keys, payloads, skip, and limit.

#### Scenario: Full-sort pipelines
- **WHEN** `MATCH (p:Person) RETURN p.ID, p.firstName ORDER BY p.firstName` is mapped
- **THEN** the scan and an order-by sink form a child pipeline, and the root pipeline starts with the order-by scan, depends on it, and has one worker

#### Scenario: Top-k explanation
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*) AS c ORDER BY c DESC LIMIT 1` is mapped
- **THEN** the plan has a top-k sink and a top-k scan above the aggregate scan, and their explanation shows the key `c`, skip 0, and limit 1

#### Scenario: Skip without limit
- **WHEN** `MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 3` is mapped
- **THEN** the plan uses the full-sort operators, and a skip operator above the order-by scan keeps skip 3

### Requirement: Order-by native oracle
A fixed set of ordered queries SHALL have results captured from native `v0.21.1` in the pipeline fixture, with native row order kept. It SHALL contain the LDBC ordered shapes and full-sort, top-k, mixed-direction, nullable-key, string-key, factorized, over-aggregate, and window cases. Each SHALL run with one and several workers, and each result SHALL match its capture under the tie contract.

#### Scenario: Ordered oracle under the tie contract
- **WHEN** each ordered oracle query is executed with one and with four workers
- **THEN** its rows are in a valid order of the query's keys, and its sequence of key tuples, and its multiset of rows within each tied run not cut by the window, equal the captured native result

#### Scenario: Window cut through a tie
- **WHEN** an oracle query's window ends inside a tied run
- **THEN** the rows taken from that run are a subset of that run's rows in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC ordered shapes run
- **WHEN** the LDBC regression queries 11, 17, and 19 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result matches its captured native result under the rules above
