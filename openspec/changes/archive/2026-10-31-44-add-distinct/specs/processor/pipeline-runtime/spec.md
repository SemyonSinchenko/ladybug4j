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

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, order-by/top-k, rel-table count, secondary-index scan, and accumulate with unflat columns SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Intersect plan rejected
- **WHEN** a plan containing an intersect is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Aggregate plan rejected
- **WHEN** a plan containing an aggregate below an order-by is mapped
- **THEN** mapping fails with the stable diagnostic of the order-by, and no aggregate or distinct diagnostic is reported

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

## ADDED Requirements

### Requirement: Distinct pipeline cut
A distinct SHALL end a child pipeline in a hash-aggregate sink whose keys are the distinct keys and which has no aggregates. The parent pipeline's source SHALL be that sink's result scan, which depends on the child pipeline. The explanation SHALL name the native hash-aggregate operators and SHALL show the distinct's cap when it has one.

#### Scenario: Distinct pipelines
- **WHEN** `MATCH (p:Person) RETURN DISTINCT p.gender` is mapped
- **THEN** the scan and a hash-aggregate sink without aggregates form a child pipeline, and the root pipeline starts with the hash-aggregate scan and depends on it

#### Scenario: Capped distinct explanation
- **WHEN** `MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 1 LIMIT 2` is mapped
- **THEN** the hash-aggregate sink's explanation shows the cap 3, and the limit operator above the scan keeps skip 1 and limit 2

### Requirement: Distinct native oracle
A fixed set of distinct queries SHALL have results captured from native `v0.21.1` in the pipeline fixture. It SHALL contain the LDBC distinct shapes and single-key, multi-key, factorized, over-aggregate, empty-input, and capped cases. Each SHALL run with one and several workers. An uncapped result multiset SHALL equal the captured one. A capped result SHALL have the captured row count, distinct rows, all in its uncapped query's result.

#### Scenario: Distinct oracle equality
- **WHEN** each uncapped distinct oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: Capped distinct oracle
- **WHEN** each capped distinct oracle query is executed with one and with four workers
- **THEN** its result has the captured native row count, its rows are pairwise distinct, and each row is in the captured result of the same query without `SKIP` and `LIMIT`

#### Scenario: LDBC distinct shapes run
- **WHEN** the LDBC regression queries 5, 7, 8, and 10 are executed against the benchmark fixture database with one and with four workers
- **THEN** none fails, and each result equals its captured native result under the rules above
