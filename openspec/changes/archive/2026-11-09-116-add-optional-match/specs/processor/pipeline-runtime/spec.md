# Spec Delta

## ADDED Requirements

### Requirement: Optional accumulate yields a null row over empty input
An optional accumulate without a mark SHALL scan every accumulated tuple once, as a regular accumulate does. When its input is empty, it SHALL instead yield exactly one tuple with every column null, as native `ResultCollector::finalizeInternal` does for `OPTIONAL_`.

#### Scenario: First-clause optional match finds nothing
- **WHEN** `OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*), COUNT(a)` is executed with 1 and 3 workers
- **THEN** it returns one row `1, 0`

#### Scenario: First-clause optional match finds rows
- **WHEN** an optional match as the first clause matches rows
- **THEN** it returns exactly those rows and no null row

### Requirement: Expressions scan reads the outer accumulate
An expressions scan SHALL read the columns of its expressions from the table its linked accumulate collected, every tuple once, as native `mapExpressionsScan` does, without copying it again. The accumulate's table SHALL stay alive until both the expressions scan and the accumulate's own scan finish. Mapping an expressions scan without a linked accumulate SHALL fail as a planner invariant violation.

#### Scenario: Build side sees every outer value
- **WHEN** a correlated expressions-scan optional leg over 2,500 outer nodes runs with 1 and 3 workers
- **THEN** the expressions scan emits every accumulated tuple once, and the distinct above it holds each outer node ID once

#### Scenario: Null outer node ID
- **WHEN** a correlated leg's outer node ID is null because an earlier optional leg null-extended it
- **THEN** the expressions scan emits the null, the extension from it yields no neighbour, and the left join null-extends the outer row

### Requirement: Optional queries agree with native
Optional-match queries SHALL return the rows native `v0.22.1` returns for the same query over the graph-values fixture database, compared as multisets where the query's order is not total. The captures SHALL cover the first-clause, unnested, correlated and chained shapes, `WHERE` inside the leg, an aggregate over null-extended rows, a later `MATCH` over an optional variable, and node values that are null as a whole.

#### Scenario: Captured optional queries
- **WHEN** every optional-match capture runs through `Connection` with 1 and 3 workers
- **THEN** each result equals its capture

#### Scenario: Results equal the reference
- **WHEN** the optional-match queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering, where a null bound node has no neighbours;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks, and with path tracking for directed patterns;
- path-property probe over a path-tracking recursive extend, with its node and relationship property build sides;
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

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a `MARK` or `COUNT` join type, intersect, cross product, rel-table count, and secondary-index scan SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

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

#### Scenario: Uncorrelated optional leg rejected
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID` is executed
- **THEN** mapping fails with `LBJ-processor-cross-product`, and the memory governor and snapshot registry are unchanged

### Requirement: Accumulate with unflat payloads
A regular accumulate SHALL map and execute when its payloads lie in unflat groups, as native `mapAccumulate` does. Its scan SHALL return every accumulated tuple, multiplicity included, exactly once: payloads in one group as dense batches into that group, payloads in several groups one tuple per batch with each payload in its own group. An optional accumulate SHALL map the same way. A logical accumulate carries no mark, so no marked accumulate reaches mapping. A payload whose type has no supported vector layout SHALL fail at mapping with the stable `LBJ-processor-accumulate-factorized` diagnostic.

#### Scenario: Probe-to-build semi mask over a carried part
- **WHEN** a WITH query whose carried part feeds the probe side of a hash join is optimized with statistics that choose a probe-to-build semi mask, and is executed with 1 and 3 workers
- **THEN** it returns the result of the same plan without the semi mask

#### Scenario: Several unflat groups
- **WHEN** an accumulate whose payloads lie in a flat group and an unflat group, or in two unflat groups, is executed
- **THEN** its scan returns every tuple of the input once, and the plan returns the result of the same plan without the accumulate

#### Scenario: Optional accumulate maps
- **WHEN** an unmarked optional accumulate over a node-table scan is mapped
- **THEN** mapping succeeds, as for a regular accumulate

#### Scenario: Optional accumulate stays deferred
- **WHEN** a logical accumulate is built
- **THEN** it holds only its accumulate type, child and schema, so a marked optional accumulate cannot reach mapping

### Requirement: Join and mask pipeline dependencies
A hash join's build pipeline SHALL be an explicit dependency of the pipeline holding its probe. A pipeline holding a semi-mask consumer SHALL depend on the pipeline holding its producer. The direction of each mask dependency SHALL follow the plan's SIP dependency. Under `BUILD_DEPENDS_ON_PROBE` over an accumulate, the pipeline ending in the accumulate SHALL precede the build pipeline that scans it, and both SHALL precede the probe pipeline. A cyclic dependency SHALL fail at mapping; because a masker's targets always lie in the subtree opposite its join's build sink or accumulate, a cycle is a planner invariant violation rather than a user-facing diagnostic.

#### Scenario: Build pipeline before probe
- **WHEN** a single hash-join plan is mapped
- **THEN** the build side forms a child pipeline ending in the build sink, and the probe pipeline lists it as a dependency

#### Scenario: Mask producer before consumer
- **WHEN** a build-to-probe SIP plan is mapped
- **THEN** the pipeline holding the targeted probe-side scan depends on the pipeline holding the semi masker, and the explanation shows that dependency

#### Scenario: Nested joins
- **WHEN** a plan with two stacked hash joins is mapped
- **THEN** each build pipeline finishes and finalizes before the pipeline holding its probe starts

#### Scenario: Correlated optional leg order
- **WHEN** a correlated expressions-scan optional leg is mapped
- **THEN** the pipeline ending in the probe side's accumulate finishes first, the build pipeline starting at the expressions scan depends on it, and the probe pipeline starting at the accumulate's scan depends on both

### Requirement: Uncorrelated parts keep the cross-product placeholder
A later part whose graph shares no node with the previous plan, and an uncorrelated optional leg, SHALL plan a native cross product, regular or optional, and SHALL then fail at mapping with the cross-product contract's stable unsupported-feature diagnostic, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Match after a keyless aggregate
- **WHEN** `MATCH (a:Person) WITH COUNT(*) AS n MATCH (b:Person) RETURN b.ID, n` is executed
- **THEN** it fails with `LBJ-processor-cross-product`, and the memory governor and snapshot registry are unchanged

### Requirement: Cancellation and failure across parts
Cancellation, a memory denial, or an evaluation error in any part of a multi-part plan or any optional leg SHALL cancel and join every pipeline, close every untransferred lease, and return no partial result, as for a single-part plan.

#### Scenario: Cancel in the second part
- **WHEN** a query is cancelled while its second part probes a join built from the first part's aggregate
- **THEN** the stream fails with the cancellation diagnostic, and buffer, lease and memory counters return to their baseline

#### Scenario: Cancel in a correlated optional leg
- **WHEN** a query is cancelled, denied memory, or fails evaluation while the build side of a correlated optional leg scans the outer accumulate
- **THEN** the stream fails with that diagnostic, and buffer, lease and memory counters return to their baseline
