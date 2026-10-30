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

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, distinct, order-by/top-k, rel-table count, secondary-index scan, and accumulate with unflat columns SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Intersect plan rejected
- **WHEN** a plan containing an intersect is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Aggregate plan rejected
- **WHEN** a plan containing an aggregate below a distinct or an order-by is mapped
- **THEN** mapping fails with the stable diagnostic of the distinct or order-by, and no aggregate diagnostic is reported

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

## ADDED Requirements

### Requirement: Aggregate pipeline cut
An aggregate SHALL end a child pipeline in its sink. The parent pipeline's source SHALL be the aggregate's result scan, which depends on that child pipeline. A grouped aggregate SHALL map to the native hash-aggregate operators and an ungrouped aggregate to the native simple-aggregate operators, and the explanation SHALL name them.

#### Scenario: Grouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN p.gender, COUNT(*)` is mapped
- **THEN** the scan and the hash-aggregate sink form a child pipeline, and the root pipeline starts with the hash-aggregate scan and depends on it

#### Scenario: Ungrouped aggregate pipelines
- **WHEN** `MATCH (p:Person) RETURN COUNT(*)` is mapped
- **THEN** the plan uses the simple-aggregate sink and scan with the same pipeline cut

### Requirement: Aggregate native oracle
A fixed set of aggregate queries SHALL have results captured from native `v0.21.1` in the pipeline fixture. It SHALL contain the runnable LDBC aggregate shapes and grouped, ungrouped, empty-input, and multi-function cases. Each SHALL execute with one and with several workers, and its result multiset SHALL equal the captured result.

#### Scenario: Aggregate oracle equality
- **WHEN** each aggregate oracle query is executed with one and with four workers
- **THEN** its result multiset equals the captured native result

#### Scenario: LDBC aggregate shapes run
- **WHEN** the LDBC regression queries 12–16, 18, 20, and 21–29 are prepared against the benchmark fixture database
- **THEN** none fails with an aggregate diagnostic
