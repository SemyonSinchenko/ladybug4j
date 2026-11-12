# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering, where a null bound node has no neighbours;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks, and with path tracking for directed patterns;
- path-property probe over a path-tracking recursive extend, with its node and relationship property build sides;
- count extend chain and count anti-edge chain, each as an iterative pipeline whose one count row a factorized-table scan reads;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan, empty result, and expressions scan over an outer accumulate;
- regular accumulate with flat or unflat columns, and optional accumulate without a mark;
- inner and left hash join on node internal-ID keys, as a build sink and a probe operator;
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

#### Scenario: Recursive extend executes
- **WHEN** a variable-length plan with build-to-probe SIP is executed against the benchmark fixture database
- **THEN** it returns the reference result, the recursive extend runs in its own pipeline, and a factorized-table scan feeds the hash-join probe

#### Scenario: Path-property probe executes
- **WHEN** a plan with a path-property probe over a path-tracking recursive extend is executed against the graph-values fixture database
- **THEN** it returns the reference result, and the probe's build sides finish in their own pipelines before the probe reads its first row

#### Scenario: Optional match executes
- **WHEN** plans with an optional match as the first clause, an unnested optional leg, a correlated expressions-scan optional leg, and two chained correlated legs are executed against the graph-values fixture database
- **THEN** each returns the native capture's rows

#### Scenario: Count chains execute
- **WHEN** a plan whose keyless `COUNT(*)` the optimizer rewrote to `COUNT_EXTEND_CHAIN` or `COUNT_ANTI_EDGE_CHAIN` is executed over an in-memory graph with one and with three workers
- **THEN** it returns the count of the same query planned without the rewrite, and the execution leaves no outstanding lease
