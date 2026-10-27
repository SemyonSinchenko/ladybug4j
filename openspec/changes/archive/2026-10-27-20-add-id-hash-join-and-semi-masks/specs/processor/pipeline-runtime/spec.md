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

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, aggregate, distinct, order-by/top-k, rel-table count, secondary-index scan, and accumulate with unflat columns SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Intersect plan rejected
- **WHEN** a plan containing an intersect is mapped
- **THEN** mapping fails with the stable intersect diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Aggregate plan rejected
- **WHEN** a plan containing an aggregate, distinct, or order-by is mapped
- **THEN** mapping fails with the stable diagnostic of that operator

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

## ADDED Requirements

### Requirement: Join and mask pipeline dependencies
A hash join's build pipeline SHALL be an explicit dependency of the pipeline holding its probe. A pipeline holding a semi-mask consumer SHALL depend on the pipeline holding its producer. The direction of each mask dependency SHALL follow the plan's SIP dependency. A cyclic dependency SHALL fail at mapping; because a masker's targets always lie in the subtree opposite its join's build sink or accumulate, a cycle is a planner invariant violation rather than a user-facing diagnostic.

#### Scenario: Build pipeline before probe
- **WHEN** a single hash-join plan is mapped
- **THEN** the build side forms a child pipeline ending in the build sink, and the probe pipeline lists it as a dependency

#### Scenario: Mask producer before consumer
- **WHEN** a build-to-probe SIP plan is mapped
- **THEN** the pipeline holding the targeted probe-side scan depends on the pipeline holding the semi masker, and the explanation shows that dependency

#### Scenario: Nested joins
- **WHEN** a plan with two stacked hash joins is mapped
- **THEN** each build pipeline finishes and finalizes before the pipeline holding its probe starts
