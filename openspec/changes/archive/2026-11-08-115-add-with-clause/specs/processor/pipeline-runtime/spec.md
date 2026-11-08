# Spec Delta

## ADDED Requirements

### Requirement: Accumulate with unflat payloads
A regular accumulate SHALL map and execute when its payloads lie in unflat groups, as native `mapAccumulate` does. Its scan SHALL return every accumulated tuple, multiplicity included, exactly once: payloads in one group as dense batches into that group, payloads in several groups one tuple per batch with each payload in its own group. A non-regular accumulate SHALL keep failing at mapping with the stable `LBJ-processor-accumulate-factorized` diagnostic.

#### Scenario: Probe-to-build semi mask over a carried part
- **WHEN** a WITH query whose carried part feeds the probe side of a hash join is optimized with statistics that choose a probe-to-build semi mask, and is executed with 1 and 3 workers
- **THEN** it returns the result of the same plan without the semi mask

#### Scenario: Several unflat groups
- **WHEN** an accumulate whose payloads lie in a flat group and an unflat group, or in two unflat groups, is executed
- **THEN** its scan returns every tuple of the input once, and the plan returns the result of the same plan without the accumulate

#### Scenario: Optional accumulate stays deferred
- **WHEN** a plan with a non-regular accumulate is mapped
- **THEN** mapping fails with `LBJ-processor-accumulate-factorized` before a snapshot is acquired

### Requirement: Multi-part plans execute on the existing operators
A plan of several query parts SHALL map onto the existing physical operators only. A WITH boundary SHALL add a pipeline cut only where its part's plan has a sink (aggregate, distinct, order-by or top-k, or the build side of the join the next part adds). A plain carried projection, filter, multiplicity reducer and limit SHALL stream in the pipeline of the operators below them.

#### Scenario: Plain WITH streams
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b WHERE b.ID > 1 RETURN a.ID, b.ID` is mapped
- **THEN** it forms one pipeline whose sink is the result collector

#### Scenario: Aggregating WITH followed by a correlated match
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c MATCH (a)-[:studyAt]->(o:Organisation) RETURN o.name, c` is mapped
- **THEN** the aggregate ends one pipeline, the join build ends another, and the probe pipeline starts from the aggregate's scan

#### Scenario: Results equal the reference
- **WHEN** the WITH queries of the unit suite run over in-memory sources with 1 and 3 workers, in interpreted, eager and adaptive execution
- **THEN** each result equals its hand-derived expectation, as a multiset where the query's order is not total

### Requirement: Limits inside a part are global
A limit in a non-final part SHALL bound the rows that reach the next part to exactly its skip and count over all workers, as a `RETURN` limit does. A top-k in a non-final part SHALL deliver exactly its first rows in order to the next part.

#### Scenario: WITH limit across workers
- **WHEN** `MATCH (a:Person) WITH a SKIP 2 LIMIT 5 MATCH (a)-[:knows]->(b:Person) RETURN COUNT(DISTINCT a.ID)` runs with 3 workers over a table of at least 7 persons who all know someone
- **THEN** the count is 5

#### Scenario: Top-k feeds the next part
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID DESC LIMIT 2 MATCH (a)-[:knows]->(b:Person) RETURN DISTINCT a.ID` runs with 3 workers over an in-memory graph where every person knows someone
- **THEN** the result is the two largest person IDs

### Requirement: Uncorrelated parts keep the cross-product placeholder
A later part whose graph shares no node with the previous plan SHALL plan a native cross product and SHALL then fail at mapping with the cross-product contract's stable unsupported-feature diagnostic, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Match after a keyless aggregate
- **WHEN** `MATCH (a:Person) WITH COUNT(*) AS n MATCH (b:Person) RETURN b.ID, n` is executed
- **THEN** it fails with `LBJ-processor-cross-product`, and the memory governor and snapshot registry are unchanged

### Requirement: Cancellation and failure across parts
Cancellation, a memory denial, or an evaluation error in any part of a multi-part plan SHALL cancel and join every pipeline, close every untransferred lease, and return no partial result, as for a single-part plan.

#### Scenario: Cancel in the second part
- **WHEN** a query is cancelled while its second part probes a join built from the first part's aggregate
- **THEN** the stream fails with the cancellation diagnostic, and buffer, lease and memory counters return to their baseline

### Requirement: Steady-state allocation across a WITH boundary
A WITH boundary SHALL add no per-row and no per-steady-state-batch allocation beyond the documented shells of the operators its plan contains.

#### Scenario: Warm carried batches
- **WHEN** a carried projection with a filter and a correlated join runs warm over at least 64 batches
- **THEN** per-thread allocated bytes per batch measured with `ThreadMXBean` stay within the budget of the same operators in a single-part plan

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks, and with path tracking for directed patterns;
- path-property probe over a path-tracking recursive extend, with its node and relationship property build sides;
- node label filter, filter, projection, flatten, skip/limit, and multiplicity reducer;
- dummy scan and empty result;
- regular accumulate with flat or unflat columns;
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

#### Scenario: Recursive extend executes
- **WHEN** a variable-length plan with build-to-probe SIP is executed against the benchmark fixture database
- **THEN** it returns the reference result, the recursive extend runs in its own pipeline, and a factorized-table scan feeds the hash-join probe

#### Scenario: Path-property probe executes
- **WHEN** a plan with a path-property probe over a path-tracking recursive extend is executed against the graph-values fixture database
- **THEN** it returns the reference result, and the probe's build sides finish in their own pipelines before the probe reads its first row

### Requirement: Mapped but deferred operators fail at mapping
Hash join on non-ID keys or with a join type other than `INNER`, intersect, cross product, rel-table count, secondary-index scan, and non-regular accumulate SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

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
