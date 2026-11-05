## ADDED Requirements

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path that its pattern matches, with the bound node ID, the neighbour node ID and the path length, as native does with path tracking off. The multiset of rows SHALL equal native's for every bound, direction, semantic, predicate and table set this change supports. A dependent pipeline SHALL read the rows through a factorized-table scan.

#### Scenario: Multiplicity in counts
- **WHEN** `MATCH (a)-[:R*1..3]->(b) WHERE a.id = 0 RETURN count(*)` runs on a graph with parallel edges and cycles
- **THEN** the count equals the number of walks of length 1 to 3 from node 0 that a plain-Java reference computes

#### Scenario: Endpoint properties and length
- **WHEN** `MATCH p = (a)-[:R*1..2]->(b) WHERE a.id = 0 RETURN b.id, length(p)` runs
- **THEN** every walk contributes one row with its destination's `id` and its length, duplicates included

#### Scenario: Empty results
- **WHEN** a recursive pattern starts from a node without outgoing edges with bounds 1..3, or from no source at all
- **THEN** the result is empty and no level is dispatched

#### Scenario: Direction
- **WHEN** the same pattern runs with `->`, `<-` and undirected over a table stored in both directions
- **THEN** the results equal the reference's forward, backward and both-direction walks, where the undirected form follows each edge in both directions

### Requirement: Recursive extend sources
A recursive extend SHALL run one search per source node, in ascending table and offset order. Its sources SHALL be the visible nodes of its bound node tables, restricted to its input-node mask when it has one. A deleted node MUST NOT be a source.

#### Scenario: Input mask restricts sources
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN count(*)` runs with build-to-probe SIP
- **THEN** the profile reports exactly one source run

#### Scenario: Deleted source with zero lower bound
- **WHEN** a `*0..1` pattern runs over a node table with a deleted node
- **THEN** the deleted node produces no row, not even the length-0 row

### Requirement: Recursive relationship predicates per neighbour batch
A recursive extend SHALL evaluate its relationship predicate once per neighbour batch, through the edge-step hook, before targets are recorded. An edge for which the predicate is false or null SHALL not be followed. A property that a relationship table lacks SHALL read as null.

#### Scenario: Predicate over relationship properties
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 5)]->` runs over edges with weights 3, 6, null and 9
- **THEN** the results equal the reference that removes every edge whose weight is not above 5 before enumerating walks

#### Scenario: Predicate over a table without the property
- **WHEN** a predicate on `r.w` runs over two relationship tables of which only one has `w`
- **THEN** no edge of the other table is followed

### Requirement: Recursive node predicates on intermediate nodes
A recursive extend with a node predicate SHALL keep only paths whose intermediate nodes all satisfy it, as native's path-node mask does. The source and the destination SHALL NOT be tested.

#### Scenario: Node predicate
- **WHEN** `-[:R*1..3 (r, n | WHERE n.x = 1)]->` runs on a graph whose nodes have mixed `x` values, nulls included
- **THEN** the results equal the reference that keeps a walk only if each intermediate node has `x = 1`, whatever the source's and destination's `x`

### Requirement: Edge steps under every code-generation mode
A recursive extend's relationship predicate SHALL run on the build-time generated kernels in every code-generation mode, and its results SHALL be identical across modes. The code-generation explain output SHALL report the edge step as running on build-time kernels.

#### Scenario: Modes agree
- **WHEN** the same predicate-carrying recursive query runs in interpreted, eager, tiered, adaptive and verify modes
- **THEN** all five results are equal, and the code-generation explain output reports the edge step on build-time kernels in each

### Requirement: Recursive extend limit
A recursive extend with a pushed-down limit SHALL stop after it has produced that many rows, completing its pipeline early. It SHALL start no further source run or level and enumerate no further path.

#### Scenario: Limit stops the search
- **WHEN** a recursive query with `LIMIT 5` whose extend carries limit 5 runs from many sources
- **THEN** the result has 5 rows, the profile reports one early completion, and fewer source runs than sources

### Requirement: Recursive extend cleanup
A recursive extend's runtime, parent records, output rows and masks SHALL be leased through the query's memory governor and released on success, failure, cancellation and early close. A denied reservation SHALL fail the query with the managed memory error.

#### Scenario: Cancellation during enumeration
- **WHEN** a query is cancelled while its recursive extend enumerates paths
- **THEN** it fails with `LBJ-processor-execution-cancelled` and the query scope reports no leaked lease

#### Scenario: Memory limit
- **WHEN** a recursive query's output exceeds the query memory limit
- **THEN** it fails with the managed memory error, and the governor's outstanding bytes return to their value before the query

### Requirement: Recursive extend allocation
Running searches, recording parents, enumerating paths and writing rows SHALL allocate no Java object per node, edge, parent record, path or row. A warmed recursive extend SHALL allocate at most a documented constant per source run and per output batch.

#### Scenario: Steady-state allocation
- **WHEN** a warmed recursive extend runs 1000 sources of a seeded graph, measured with `ThreadMXBean` on the coordinator and the workers
- **THEN** allocated bytes are at most the per-run constant times the runs plus the per-batch constant times the output batches

### Requirement: Recursive extend profile
The execution profile SHALL report, per recursive extend, the parent records written and the paths enumerated and emitted, in addition to the iterative profile.

#### Scenario: Profile of a trail query
- **WHEN** a profiled trail query runs from one source
- **THEN** the profile reports one source run, its levels, its parent records, and more enumerated paths than emitted ones when the semantic rejected some

### Requirement: Recursive extend native oracle
A committed compatibility subset SHALL compare recursive queries against native `v0.22.1` on the fixture database: walk, trail and acyclic counts; bounds including 0 and an omitted upper bound; backward and undirected patterns; relationship and node predicates; two relationship tables; endpoint properties with `length`; and a limit.

#### Scenario: Oracle subset
- **WHEN** the native oracle test runs the recursive entries of the pipeline fixture manifest
- **THEN** every result equals the captured native rows as a multiset

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks;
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

#### Scenario: Recursive extend executes
- **WHEN** a variable-length plan with build-to-probe SIP is executed against the benchmark fixture database
- **THEN** it returns the reference result, the recursive extend runs in its own pipeline, and a factorized-table scan feeds the hash-join probe
