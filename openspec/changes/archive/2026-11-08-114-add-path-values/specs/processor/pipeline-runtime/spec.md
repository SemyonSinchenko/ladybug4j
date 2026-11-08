# Spec Delta

## MODIFIED Requirements

### Requirement: Implemented physical operators
Mapping and execution SHALL be implemented for:
- node table scan, including pushed column predicates and semi-mask filtering, and primary-key scan;
- extend over CSR relationships in forward, backward, and both directions, including semi-mask neighbour filtering;
- recursive extend for walk, trail and acyclic patterns, as an iterative pipeline whose rows a factorized-table scan reads, including input-node, output-node and path-node semi masks, and with path tracking for directed patterns;
- path-property probe over a path-tracking recursive extend, with its node and relationship property build sides;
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

#### Scenario: Path-property probe executes
- **WHEN** a plan with a path-property probe over a path-tracking recursive extend is executed against the graph-values fixture database
- **THEN** it returns the reference result, and the probe's build sides finish in their own pipelines before the probe reads its first row

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path that its pattern matches, with the bound node ID, the neighbour node ID and the path length, as native does with path tracking off. With path tracking on, each row SHALL also carry the path's intermediate node IDs and relationship IDs in pattern order. The multiset of rows SHALL equal native's for every bound, direction, semantic, predicate and table set this change supports. A dependent pipeline SHALL read the rows through a factorized-table scan.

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

#### Scenario: Tracked walk equals counted walk
- **WHEN** `MATCH p = (a)-[:R*1..3]->(b) WHERE a.id = 0 RETURN p` and `... RETURN b.id, length(p)` run on a graph with parallel edges and cycles
- **THEN** both return the same number of rows per destination and length, and each path's relationship IDs form a walk from `a` to `b`

## ADDED Requirements

### Requirement: Path-property probe results
The path-property probe SHALL write, for each row, a RECURSIVE_REL value whose `_NODES` are the intermediate nodes and whose `_RELS` are the relationships, in pattern order. Element `_ID`s come from the recursive extend, `_LABEL`s from table IDs, properties from the build sides by `_ID`, and `_SRC`/`_DST` in stored direction. A missing build-side entry SHALL fail with a runtime invariant diagnostic, as native does.

#### Scenario: Backward pattern direction
- **WHEN** `MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) RETURN rels(e)` runs
- **THEN** every relationship element's `_SRC` and `_DST` are its stored source and destination, so each element equals the one `MATCH (a:P)-[e:KNOWS*2..2]->(b:P)` returns for the same walk in reverse order

#### Scenario: Several relationship tables
- **WHEN** `MATCH (a:P)-[e:LIKES|KNOWS*1..2]->(b) RETURN e` runs over a group of two relationship tables and a second group
- **THEN** each element's `_LABEL` is its group name, its properties are its own table's values, and properties of the other tables are null

#### Scenario: Values with trail and acyclic
- **WHEN** `TRAIL` and `ACYCLIC` patterns of length 1..3 return their path values over a graph with cycles
- **THEN** the returned paths equal the enumerated paths of that semantic, `is_trail` is true on every `TRAIL` row, and `is_acyclic` is false exactly on the `ACYCLIC` rows whose last node repeats an earlier node, because the acyclic rule never compares the last two nodes

### Requirement: Path filters after enumeration
Predicates over path values, path functions and quantifiers in `WHERE` SHALL be evaluated after the path-property probe, over the enumerated paths, as native evaluates them. Recursive comprehension predicates SHALL keep their step and node-mask placement.

#### Scenario: Quantifier filter
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) WHERE a.id = 0 AND all(r IN rels(p) WHERE r.w > 2) RETURN b.id, length(p)` runs
- **THEN** the result equals enumerating every walk and keeping those whose relationships all have `w > 2`, and the profile reports more enumerated than emitted paths when some fail

### Requirement: Path-property probe memory and cleanup
Build-side hash tables, element buffers and path result vectors SHALL be leased from the memory manager, reused across batches and released at query close. Cancellation, failure or memory denial during a build or probe SHALL cancel siblings, release every lease and publish no partial batch. Warmed probes SHALL allocate no Java object per row or element.

#### Scenario: Cancellation during probe
- **WHEN** a path-value query is cancelled during the node build side and, separately, between probe batches
- **THEN** each ends with the cancellation diagnostic, no batch is published after cancellation, and governor and lease counters return to baseline

#### Scenario: Warm probe batches
- **WHEN** a warmed path-property probe processes batches of paths of length 1 to 3, measured with `ThreadMXBean`
- **THEN** allocated bytes per batch stay within the documented per-batch constant, independent of the row count and path length

### Requirement: Path values in sorts and limits
A path value or graph list SHALL be carried through ORDER BY, top-k, SKIP and LIMIT as a payload, never as a key, and copied through the shared nested payload store.

#### Scenario: Ordered paths
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p, b.id ORDER BY b.id LIMIT 5` runs
- **THEN** it returns the five paths with the smallest `b.id`, each path equal to its unsorted value, under the order-by tie contract

### Requirement: Path value native oracle
A committed compatibility subset SHALL compare path-value queries against native `v0.22.1` captures on the graph-values fixture: path, recursive relationship, `nodes`, `rels`, `properties`, `is_trail` and `is_acyclic` results over one and several relationship tables, length-0 and length-1 paths, null properties, trail and acyclic, backward patterns, projection lists and quantifier filters.

#### Scenario: Path oracle subset
- **WHEN** the path-value compatibility test runs the captured queries
- **THEN** every rendered result equals the committed native capture, as a multiset where the capture's order is not total
