# relational-operators Specification

## Purpose
Defines the results of the physical operators that compose query parts: accumulate and its scans, optional matches, multi-part plans, subqueries, cross product, UNION, UNWIND, table function calls, secondary index scans, recursive extends with their path values, and the operators that stay unmapped. Runtime rules (pipelines, cancellation, resources) come from `processor/pipeline-runtime`.

## Requirements

### Requirement: Accumulate stores its input
A regular accumulate SHALL map and execute whether its payloads lie in flat or unflat groups. Payloads in one group SHALL be stored as that group's selected rows and scanned as dense batches into that group. Payloads in several groups SHALL be stored as factorized tuples: one per input batch, repeated per multiplicity, holding each flat payload's value and each unflat group's selected rows as one list; a batch in which any group selects no row SHALL store none.

#### Scenario: Several unflat groups
- **WHEN** an accumulate whose payloads lie in a flat group and an unflat group, or in two unflat groups, is executed, including input batches whose unflat group selects no row
- **THEN** its scan returns every tuple of the input once, no tuple is stored for an empty batch, and the plan returns the result of the same plan without the accumulate

#### Scenario: Probe-to-build semi mask over a carried part
- **WHEN** a WITH query whose carried part feeds the probe side of a hash join is optimized with statistics that choose a probe-to-build semi mask, and is executed with 1 and 3 workers
- **THEN** it returns the result of the same plan without the semi mask

#### Scenario: Payload without a vector layout
- **WHEN** an accumulate payload's type has no supported vector layout
- **THEN** mapping fails with the stable `LBJ-processor-accumulate-factorized` diagnostic

### Requirement: Factorized table scan
The scan of a factorized table SHALL emit each stored tuple as one batch, with the flat payloads in their single-state group and each list whole in its own group. A list longer than its group's output chunk SHALL be emitted in pieces of that chunk's capacity, every combination of the pieces of a tuple's lists once. A tuple with a cut list SHALL be emitted once per list slice. The scan SHALL return every tuple of the accumulate's input, multiplicity included, exactly once.

#### Scenario: One batch per stored tuple
- **WHEN** an accumulate over a flat group and an unflat group receives batches whose unflat group selects several rows
- **THEN** its table holds one tuple per non-empty input batch, and its scan emits one batch per tuple whose unflat chunk selects that batch's rows

#### Scenario: Multiplicity repeats the tuple
- **WHEN** an accumulate over two unflat groups receives batches with multiplicity 2
- **THEN** its scan emits every stored tuple twice, each batch with multiplicity one, and the plan's result counts every row twice

#### Scenario: Lists longer than the scan's chunk
- **WHEN** a factorized table's lists are longer than the output chunks of its scan's pipeline
- **THEN** the scan emits every combination of list pieces once, and the result equals the result with chunks large enough for every list

#### Scenario: A cut list emits every row once
- **WHEN** a tuple scan whose first of 12 tuples holds 200 of 300 list rows feeds an expanding pipeline with 2, 4 and 8 workers
- **THEN** the result equals that of one worker

### Requirement: Expressions scan reads the outer accumulate
An expressions scan SHALL read its columns from its linked accumulate's table, every tuple once, without copying it; over a factorized table it SHALL read only flat payloads, one row per stored tuple, and reading a list column SHALL fail at mapping as a planner invariant violation. The table SHALL stay alive until the expressions scan and the accumulate's own scan finish. An expressions scan without a linked accumulate SHALL fail at mapping as a planner invariant violation.

#### Scenario: Build side sees every outer value
- **WHEN** a correlated expressions-scan optional leg over 2,500 outer nodes runs with 1 and 3 workers
- **THEN** the expressions scan emits every accumulated tuple once, and the distinct above it holds each outer node ID once

#### Scenario: Expressions scan over a factorized table
- **WHEN** a correlated optional leg's outer accumulate holds the flattened correlated node and an unflat group, and its expressions scan reads the correlated node's internal ID
- **THEN** the expressions scan emits one row per stored tuple, and the query returns the hand-derived rows with 1 and 3 workers

#### Scenario: Null outer node ID
- **WHEN** a correlated leg's outer node ID is null because an earlier optional leg null-extended it
- **THEN** the expressions scan emits the null, the extension from it yields no neighbour, and the left join null-extends the outer row

### Requirement: Optional match plans
Optional matches SHALL execute as a first clause, as unnested legs, as correlated expressions-scan legs, and as chained correlated legs, null-extending each outer row whose leg matches nothing, including with `WHERE` inside the leg, aggregates over null-extended rows, a later `MATCH` over an optional variable, node values null as a whole, and legs with recursive relationships and named paths. Subqueries SHALL execute with recursive relationships and named paths inside, and a non-final `WITH` SHALL carry a recursive relationship or named path value together with the properties later parts read of its recursive relationships (such as the length `length` reads). An optional accumulate SHALL map as a regular one and yield exactly one all-null tuple over empty input; a logical accumulate SHALL carry no mark.

#### Scenario: Optional match shapes execute
- **WHEN** plans with an optional match as the first clause, an unnested optional leg, a correlated expressions-scan optional leg, and two chained correlated legs run against the graph-values fixture database with 1 and 3 workers
- **THEN** each returns its expected rows, as a multiset where the query's order is not total

#### Scenario: Recursive legs, subqueries and carried paths
- **WHEN** `OPTIONAL MATCH (a)-[:K*1..2]->(b)`, `(a)-[:K*0..2]->(b) WHERE b.id > 2` with `count(b)`, `(a)<-[:K]-(m)-[:K*0..2]->(post)` (SNB bi12's shape), `EXISTS { MATCH (a)-[:K*2..2]->(:P) }`, `COUNT { MATCH (a)-[:K*1..3]->(b:P) }`, a named recursive relationship of an unmatched leg, and paths and recursive relationships carried through `WITH` (FinBench tcr1's shape) run in every tier with 1 and 4 workers
- **THEN** each returns the rows native `v0.22.1` returns where native runs the query, and an unmatched recursive relationship is null

#### Scenario: First-clause optional match
- **WHEN** `OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*), COUNT(a)` is executed with 1 and 3 workers, and a first-clause optional match that matches rows runs
- **THEN** the first returns one row `1, 0`, and the second exactly its matched rows and no null row

#### Scenario: No marked accumulate
- **WHEN** a logical accumulate is built, and an unmarked optional accumulate over a node-table scan is mapped
- **THEN** the accumulate holds only its accumulate type, its flat expressions, child, its spread-rows flag, and schema, and mapping succeeds as for a regular accumulate

### Requirement: Multi-part plans execute on the existing operators
A plan of several query parts SHALL map onto the existing physical operators only. A WITH boundary SHALL add a pipeline cut only where its part's plan has a sink (aggregate, distinct, order-by or top-k, or the build side of the join the next part adds). A plain carried projection, filter, multiplicity reducer, and limit SHALL stream in the pipeline of the operators below them, with no per-row or per-batch allocation beyond those operators' shells.

#### Scenario: Plain WITH streams
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b WHERE b.ID > 1 RETURN a.ID, b.ID` is mapped
- **THEN** it forms one pipeline whose sink is the result collector

#### Scenario: Aggregating WITH followed by a correlated match
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c MATCH (a)-[:studyAt]->(o:Organisation) RETURN o.name, c` is mapped
- **THEN** the aggregate ends one pipeline, the join build ends another, and the probe pipeline starts from the aggregate's scan

#### Scenario: Warm carried batches
- **WHEN** a carried projection with a filter and a correlated join runs warm over at least 64 batches
- **THEN** per-thread allocated bytes per batch stay within the budget of the same operators in a single-part plan

### Requirement: Limits inside a part are global
A limit in a non-final part SHALL bound the rows that reach the next part to exactly its skip and count over all workers, as a `RETURN` limit does. A top-k in a non-final part SHALL deliver exactly its first rows in order to the next part.

#### Scenario: WITH limit across workers
- **WHEN** `MATCH (a:Person) WITH a SKIP 2 LIMIT 5 MATCH (a)-[:knows]->(b:Person) RETURN COUNT(DISTINCT a.ID)` runs with 3 workers over a table of at least 7 persons who all know someone
- **THEN** the count is 5

#### Scenario: Top-k feeds the next part
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID DESC LIMIT 2 MATCH (a)-[:knows]->(b:Person) RETURN DISTINCT a.ID` runs with 3 workers over an in-memory graph where every person knows someone
- **THEN** the result is the two largest person IDs

### Requirement: Failure in multi-part, optional, and subquery plans
Cancellation, a memory denial, or an evaluation error in any part of a multi-part plan, any optional leg, or any subquery stage (outer accumulate, expressions-scan build, count aggregate, probe) SHALL follow `processor/pipeline-runtime` "First error and cancellation": every pipeline is cancelled and joined, every untransferred lease and pin is released, and no partial result is returned.

#### Scenario: Cancel in the second part
- **WHEN** a query is cancelled while its second part probes a join built from the first part's aggregate
- **THEN** the stream fails with the cancellation diagnostic, and buffer, lease, and memory counters return to their baseline

#### Scenario: Failure in a correlated optional leg or subquery
- **WHEN** a query is cancelled, denied memory, or fails evaluation while the build side of a correlated optional leg scans the outer accumulate, and a correlated subquery query is cancelled while its build pipeline runs, with 1 and 3 workers
- **THEN** each fails with that diagnostic, and buffer, lease, memory, and snapshot counters return to their baseline

### Requirement: Subquery plans execute
Plans with `EXISTS` and `COUNT` subqueries and pattern expressions SHALL execute end to end: unnested, correlated, and nested subqueries, negated and plain pattern expressions, and subqueries in `WHERE`, in `WITH ... WHERE`, and in projections SHALL return the reference interpreter's result. A subquery over a node that an optional match null-extended SHALL yield `false` and `0` for that row.

#### Scenario: Empty subquery
- **WHEN** `MATCH (a:Person) RETURN a.ID, EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }, COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID < 0 }` runs
- **THEN** every person is returned once with `false` and `0`

#### Scenario: Negated pattern expression
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)` runs
- **THEN** it counts exactly the `knows` edges without a reverse edge

#### Scenario: Correlated leg pipeline order
- **WHEN** a correlated expressions-scan subquery runs
- **THEN** the outer accumulate finishes before the build side's expressions scan starts, and the probe pipeline starts after the build finishes

#### Scenario: Null correlated node
- **WHEN** a subquery correlates on a node that an optional match null-extended
- **THEN** each null-extended row gets `false` and `0`

### Requirement: Cross product results
A cross product SHALL return every combination of a probe tuple and a build tuple: its build side is collected once, as factorized tuples when its columns lie in several groups, and read back whole for every probe batch by each worker. A regular cross product over an empty build SHALL return no row; an optional one SHALL return each probe tuple once with its build columns null. Uncorrelated later parts, optional legs, and subqueries, and disconnected patterns SHALL run through it.

#### Scenario: Disconnected pattern
- **WHEN** `MATCH (a:P), (o:O) RETURN a.id, o.id` and a filtered variant with an extension run with 1 and 3 workers
- **THEN** every pair is returned once, and an empty side returns no row

#### Scenario: Uncorrelated optional leg
- **WHEN** `MATCH (a:P) OPTIONAL MATCH (b:O) WHERE b.id = 1 RETURN a.id, b.id` runs, and the same query whose filter matches no `O`
- **THEN** every `a` is returned with `1`, and with null in the second

#### Scenario: Match after a keyless aggregate
- **WHEN** `MATCH (a:P) WITH COUNT(*) AS n MATCH (b:P) RETURN b.id, n` runs
- **THEN** every `b` is returned with the count of `a`

#### Scenario: Uncorrelated subquery
- **WHEN** `MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.id = 3 } RETURN a.id` runs, and the same query whose subquery matches nothing
- **THEN** every `a` is returned, and no row

### Requirement: UNION results
A union SHALL return every row of each single query in order: each arm's rows are collected with their groups expanded, and a scan reads every arm's table; `UNION` SHALL return each distinct row once through a distinct over the columns. An arm SHALL supply each column at its position, whatever it repeats, and an internal ID column SHALL be nullable when it is in any arm.

#### Scenario: Union and union all
- **WHEN** `MATCH (a:P) RETURN a.g UNION ALL MATCH (b:P) RETURN b.g` and its `UNION` form run with 1 and 3 workers
- **THEN** the first returns every row of both arms and the second each group once

#### Scenario: Arms of different shapes
- **WHEN** a union of an extension, a scan returning one column twice, an empty arm, and an arm with its own order and limit runs
- **THEN** it returns every row of every arm

### Requirement: UNWIND results
An unwind SHALL emit, for each input tuple, one tuple per element of the tuple's list, the input's other groups repeating; a null or empty list SHALL emit nothing, and `[NULL]` one null element. A list that is not an input column SHALL be computed by a projection first. Elements SHALL be copied into the alias's chunk, at most its capacity per batch. An unwind of a collected node list SHALL also compute, into the same chunk, the replacement node's internal ID and every property the query reads, each extracted from the element's field of that name.

#### Scenario: Unwind cases
- **WHEN** literal, string, and nested lists, expressions over the alias, a WITH filter, two nested unwinds, lists over node properties, a carried list, `WITH DISTINCT` after an unwind, and `range(1, 5000)` are unwound with 1 and 3 workers
- **THEN** each returns its expected rows

#### Scenario: Null and empty lists
- **WHEN** `UNWIND NULL`, `UNWIND []` and `UNWIND [NULL]` run
- **THEN** they return no row, no row, and one null row

#### Scenario: Unwound nodes
- **WHEN** `MATCH (p:P) WITH collect(p) AS ps UNWIND ps AS q RETURN q.id, q.name`, the same followed by `MATCH (q)-[:K]->(b:P)`, and an unwound node that keys an aggregate and is matched again after it run in every tier with 1 and 4 workers
- **THEN** each returns the rows of the same query over the original nodes

### Requirement: Table function call source
The `TABLE_FUNCTION_CALL` source SHALL emit the bound rows of a table function call with one worker, writing at most a chunk's capacity of rows per batch into worker-owned vectors, one output variable per vector slot. It SHALL write `BOOL`, `INT32`, `INT64`, `UINT64`, `STRING`, and `STRING` list values.

#### Scenario: Rows over several batches
- **WHEN** `CALL table_info('Wide') RETURN count(*)` runs with three workers over a node table of 5000 properties
- **THEN** every property is returned once, across several batches

### Requirement: Secondary index scan rows
A secondary index scan SHALL evaluate its key once per execution, look up every visible row offset of that key through its index in ascending offset order, and emit the scan's properties for exactly those rows in batches of at most one vector. A null key SHALL yield no rows. Its results SHALL equal those of the plain scan and filter it replaces.

#### Scenario: Several rows of one key
- **WHEN** a secondary index scan's key matches several visible rows, or none
- **THEN** it emits exactly those rows, in ascending offset order, with the same values as the scan and filter it replaces

### Requirement: Unmapped operators fail before side effects
A hash join on a key processor/id-hash-join "Supported hash join shape" does not map (a nested or type-mismatched value key, a node or relationship typed as a value, or a correlated INTERVAL key) SHALL have a located physical contract, and mapping a plan containing one SHALL fail with that contract's stable unsupported-feature diagnostic (`LBJ-processor-hash-join`) before a snapshot is acquired, a buffer is allocated, or a task is scheduled. A primary-key scan planned with an index access mode the opened storage cannot provide SHALL fail mapping the same way; a planned mode that equals the planned mode of an index whose rebuild was denied after planning is provided, because its lookups scan the key column. A node scan over several tables that store a read property with different physical types SHALL fail mapping the same way with `LBJ-processor-scan-node-table`, naming the property and both tables; there is no per-table cast.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a mark or count hash join whose value key is nested or has another type on the build side is mapped
- **THEN** it fails with `LBJ-processor-hash-join` naming the key, and the memory governor and snapshot registry are unchanged, while `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = a.ID } RETURN a.ID` maps

#### Scenario: Property with different physical types
- **WHEN** `MATCH (n) RETURN sum(n.id)` runs where `A.id` is `INT64` and `C.id` is `INT32`, and so do `MATCH (n:A:C) RETURN count(*)` and `MATCH (a:A)-[:S]->(b) RETURN b.id`, where `S` reaches only `A`
- **THEN** the first fails with `LBJ-processor-scan-node-table`, and the others run

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

#### Scenario: Rebuild denied after planning
- **WHEN** a primary-key scan planned with its index's planned mode is mapped against storage whose index rebuild was denied since, and a plan with another mode is mapped against the same storage
- **THEN** the first maps, and the second fails with `LBJ-processor-primary-key-scan-node-table`

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path its pattern matches, with the bound node ID, the neighbour node ID, and the path length; with path tracking on, each row SHALL also carry the path's intermediate node IDs and relationship IDs in pattern order. The rows SHALL equal the paths its semantic enumerates for every bound, direction, predicate, and table set the binder admits; a distinct-result-form mark SHALL keep the query's result. A factorized-table scan SHALL read the rows.

#### Scenario: Walk counts and lengths
- **WHEN** `MATCH (a)-[:R*1..3]->(b) WHERE a.id = 0 RETURN count(*)`, `MATCH p = (a)-[:R*1..2]->(b) WHERE a.id = 0 RETURN b.id, length(p)` and `... RETURN p` run on a graph with parallel edges and cycles
- **THEN** the count equals the walks of length 1 to 3 from node 0 that a plain-Java reference computes, every walk contributes one row with its destination and length, duplicates included, and each tracked path's relationship IDs form a walk from `a` to `b`

#### Scenario: Empty results
- **WHEN** a recursive pattern starts from a node without outgoing edges with bounds 1..3, or from no source at all
- **THEN** the result is empty and no level is dispatched

#### Scenario: Direction
- **WHEN** the same pattern runs with `->`, `<-` and undirected over a table stored in both directions
- **THEN** the results equal the reference's forward, backward, and both-direction walks, where the undirected form follows each edge in both directions

#### Scenario: Marked extends keep query results
- **WHEN** time-respecting queries over the temporal workload run with their extends marked distinct-sources and distinct-endpoints
- **THEN** the extends emit fewer rows than walks, and both query results equal those of the unmarked extends

### Requirement: Recursive extend sources
A recursive extend SHALL run one search per source node in ascending table and offset order; a time-respecting extend SHALL run its sources in batches in that order. With the execution option `parallelWalkSources` on (the default; engine option `graph.parallelWalkSources`), a walk that is not enumerating, not recording, not a shortest-path search, not time-respecting and has no limit, run with more than one worker and more than 64 sources per worker (masked sources counted exactly), SHALL instead run its sources on every worker: each worker claims morsels of 256 source offsets in table and offset order and runs each claimed source on its own runtime with its levels inline, appending its output batches to the shared rows one worker at a time; the rows SHALL be the serial run's as a multiset, in an unspecified order, and the run SHALL be counted under the `PARALLEL_SOURCE_WALKS` profile metric. Its sources SHALL be the visible nodes of its bound node tables, restricted to its input-node mask when it has one. A deleted node MUST NOT be a source.

A plain walk (not recording, not time-respecting, no shortest-path search, no relationship predicate, no limit) masked at its input node, its output node or both, whose every relationship step stores the opposite direction, SHALL be mapped with a reversed graph and print `reversible` in its description. When such a walk starts, with its masks final, it SHALL count the masked nodes of its bound tables and of its output tables, an end or table without a mask (none planned, or one its masker disabled) counting every node, and, when the output count times 4 is at most the input count, run from the output end instead: one search per visible output-end node in ascending table and offset order over the reversed graph, ending at input-end nodes of its bound tables, each row emitted with its bound and neighbour IDs swapped back. The rows, their walk multiplicities, walk counts and distinct triples SHALL equal those of the forward walk, and the run SHALL be counted under the `REVERSED_WALKS` profile metric.

#### Scenario: Input mask restricts sources
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN count(*)` runs with build-to-probe SIP, and a batched time-respecting query filtered on `a.id < 1000` runs with build-to-probe SIP over more accounts than one batch
- **THEN** the first reports exactly one source run, and the second one source run per account with `id < 1000` in the source batches that hold them

#### Scenario: Deleted source with zero lower bound
- **WHEN** a `*0..1` pattern runs over a node table with a deleted node
- **THEN** the deleted node produces no row, not even the length-0 row

#### Scenario: A walk starts at the smaller masked end
- **WHEN** a walk over a graph stored in both directions, with cycles, parallel edges and self loops, runs with bounds 0..2, 1..1, 1..3 and 2..3, as every walk, distinct walks and weighted walks, with six input nodes and one output node, one input node and six output nodes, an unmasked input end and one output node, and one input node and an unmasked output end, once with a reversed graph and once without
- **THEN** both runs return the same rows with the same multiplicities, and only the runs with a reversed graph and the smaller output end report one reversed walk

#### Scenario: Reply threads from the smaller end
- **WHEN** `MATCH (m:M)-[r:R*0..12]->(root:M) WHERE <reply filter> AND <root filter> RETURN m.id, root.id, length(r)` runs over a 2000-message reply tree with 1 and 4 workers in interpreted and eager execution, with filters whose estimates hold and with filters the estimator prices at its default selectivity (every message as replies, three roots)
- **THEN** each returns the hand-derived walks, its extend prints `reversible`, it runs one source per node of the smaller end, and only the misestimated query reports a reversed walk

#### Scenario: Source-parallel walks return the serial rows
- **WHEN** walks of lengths 1..3 and 0..2, a walk with a null-tolerant step predicate, weighted walks under a count, distinct walks, a walk with masked sources, a walk from the smaller masked end and a walk from 20 sources run over a 2,000-node graph with self loops and parallel edges at one worker and at four workers with the option off and on
- **THEN** every run returns the one-worker rows as a multiset, and only the four-worker runs with the option on and more than 256 sources report one parallel source walk

#### Scenario: Cancelling a source-parallel walk
- **WHEN** a source-parallel walk of four workers is cancelled while it emits rows
- **THEN** the query fails with `LBJ-processor-execution-cancelled`, the governor's outstanding bytes return to zero and the query scope reports no leaked lease

#### Scenario: Steady-state allocation of a source-parallel walk
- **WHEN** warmed source-parallel walks of 1000 and 2000 sources with 100 rows per source run on four workers, under the allocation measurement of the coordinator and the workers
- **THEN** the smallest growth between the two runs over five rounds is at most the documented per-run constant times the 1000 extra sources plus the per-batch constant times the extra output batches

### Requirement: Recursive predicates
A recursive extend SHALL evaluate its relationship predicate once per neighbour batch through the edge-step hook before targets are recorded, following no edge whose predicate is false or null (a property a relationship table lacks reads as null), on the build-time generated kernels with equal results in every code-generation mode. A node predicate SHALL keep only paths whose intermediate nodes all satisfy it, through the path-node mask; source and destination are not tested.

#### Scenario: Predicate over relationship properties
- **WHEN** `-[:R*1..3 (r, n | WHERE r.w > 5)]->` runs over edges with weights 3, 6, null and 9, and a predicate on `r.w` runs over two relationship tables of which only one has `w`
- **THEN** the results equal the reference that removes every edge whose weight is not above 5 before enumerating walks, and no edge of the table without `w` is followed

#### Scenario: Node predicate
- **WHEN** `-[:R*1..3 (r, n | WHERE n.x = 1)]->` runs on a graph whose nodes have mixed `x` values, nulls included
- **THEN** the results equal the reference that keeps a walk only if each intermediate node has `x = 1`, whatever the source's and destination's `x`

#### Scenario: Modes agree
- **WHEN** the same predicate-carrying recursive query runs in interpreted, eager, tiered, adaptive, and verify modes
- **THEN** all five results are equal, and the code-generation explain output reports the edge step on build-time kernels in each

### Requirement: Recursive extend limit, resources, and counters
A recursive extend with a pushed-down limit SHALL stop after that many rows, completing early (`processor/pipeline-runtime` "Early completion") and starting no further source run or level. Its state SHALL follow `processor/pipeline-runtime` "Operator resource contract", with no Java object per node, edge, path, or row. The profile SHALL add parent records and paths enumerated and emitted to `processor/pipeline-runtime` "Iterative pipeline profile counters".

#### Scenario: Limit stops the search
- **WHEN** a recursive query with `LIMIT 5` whose extend carries limit 5 runs from many sources
- **THEN** the result has 5 rows, the profile reports one early completion, and fewer source runs than sources

#### Scenario: Cancellation and memory limit
- **WHEN** a query is cancelled while its recursive extend enumerates paths, and a recursive query's output exceeds the query memory limit
- **THEN** the first fails with `LBJ-processor-execution-cancelled` and the query scope reports no leaked lease; the second fails with `LBJ-processor-memory-limit` and the governor's outstanding bytes return to their value before the query

#### Scenario: Steady-state allocation
- **WHEN** a warmed recursive extend runs 1000 sources of a seeded graph, under the steady-state allocation measurement on the coordinator and the workers
- **THEN** allocated bytes are at most the documented per-run constant times the runs plus the per-batch constant times the output batches

#### Scenario: Profile of a trail query
- **WHEN** a profiled trail query runs from one source
- **THEN** the profile reports one source run, its levels, its parent records, and more enumerated paths than emitted ones when the semantic rejected some

### Requirement: Recursive extend with step state
A `RECURSIVE_EXTEND` with an applied time-respecting condition SHALL run its sources in batches through the state-carrying search on the coordinator, emit each passing level entry at or above the lower bound once per walk, or once when the extend is marked with a distinct result form, keep the input and output masks and the limit, and lease its level buffers from the execution's governor.

#### Scenario: Limit with batched sources
- **WHEN** a rewritten query whose extend carries limit 5 runs from fewer and from more sources than one batch holds
- **THEN** it returns 5 rows and starts no further source batch after the limit is reached

#### Scenario: Cancellation reaches every level
- **WHEN** the stop signal is set before a level is computed
- **THEN** the search returns without the level

### Requirement: Shortest-path results
A shortest-path recursive extend SHALL return, per source and each other destination reached within the upper bound's hops, the shortest paths: by hops for `SHORTEST`/`ALL SHORTEST`, by summed weights, as the row's cost, for `WSHORTEST`/`ALL WSHORTEST`. `ALL` kinds return all of them (weighted: those visiting no node twice), others exactly one, unspecified which; unreached destinations give no row. A node failing the node predicate is still a destination but no path continues through it.

#### Scenario: Unweighted kinds
- **WHEN** `SHORTEST` and `ALL SHORTEST` patterns with upper bounds 1, 2, 3 and 5 run over a cyclic graph with parallel edges, a self-loop and an unreachable node, with 1 and 3 workers
- **THEN** `ALL SHORTEST` returns exactly the reference's fewest-hop simple paths and `SHORTEST` one of them per source and destination, and a destination beyond the upper bound or unreachable returns no row

#### Scenario: Weighted kinds
- **WHEN** `WSHORTEST` and `ALL WSHORTEST` patterns over a `DOUBLE` and an `INT64` weight with zero-weight edges and ties run with upper bounds 1, 2, 3 and 5
- **THEN** `ALL WSHORTEST` returns exactly the reference's lowest-cost simple paths with their costs and `WSHORTEST` one of them per source and destination

#### Scenario: Predicates
- **WHEN** a shortest pattern has a node predicate that one intermediate node fails, or a relationship predicate that drops one edge
- **THEN** the results equal the reference that tests the node predicate on intermediate nodes and the relationship predicate on every edge

### Requirement: Invalid shortest-path weights
A weighted shortest-path search that reaches a relationship whose weight is negative or null SHALL fail the query with `LBJ-processor-execution-failed`, a runtime value error whose message names the offending weight (or that it is null) and the search function: `WEIGHTED_SP_DESTINATIONS` when the path value is not used, `WEIGHTED_SP_PATHS` when it is, and `ALL_WEIGHTED_SP_PATHS` for `ALL WSHORTEST`.

#### Scenario: Negative weight
- **WHEN** a `WSHORTEST` pattern returning only the destination, one returning the path, and an `ALL WSHORTEST` pattern reach a relationship of weight -1
- **THEN** each fails with `LBJ-processor-execution-failed`, a message naming the weight `-1` and `WEIGHTED_SP_DESTINATIONS`, `WEIGHTED_SP_PATHS` and `ALL_WEIGHTED_SP_PATHS` respectively

#### Scenario: Null weight
- **WHEN** a weighted shortest pattern reaches a relationship whose weight is null
- **THEN** it fails with `LBJ-processor-execution-failed`, a message saying the weight is null and naming the same function

### Requirement: Path-property probe results
The path-property probe SHALL write, for each row, a RECURSIVE_REL value whose `_NODES` are the intermediate nodes and whose `_RELS` are the relationships, in pattern order. Element `_ID`s SHALL come from the recursive extend, `_LABEL`s from table IDs, properties from the build sides by `_ID`, and `_SRC`/`_DST` in stored direction. A missing build-side entry SHALL fail with a runtime invariant diagnostic.

#### Scenario: Backward pattern direction
- **WHEN** `MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) RETURN rels(e)` runs
- **THEN** every relationship element's `_SRC` and `_DST` are its stored source and destination, so each element equals the one `MATCH (a:P)-[e:KNOWS*2..2]->(b:P)` returns for the same walk in reverse order

#### Scenario: Several relationship tables
- **WHEN** `MATCH (a:P)-[e:LIKES|KNOWS*1..2]->(b) RETURN e` runs over a group of two relationship tables and a second group
- **THEN** each element's `_LABEL` is its group name, its properties are its own table's values, and properties of the other tables are null

#### Scenario: Values with trail and acyclic
- **WHEN** `TRAIL` and `ACYCLIC` patterns of length 1..3 return their path values over a graph with cycles
- **THEN** the returned paths equal the enumerated paths of that semantic, `is_trail` is true on every `TRAIL` row, `is_acyclic` is true on every `ACYCLIC` row, and the `ACYCLIC` rows are exactly the walks whose `is_acyclic` is true

### Requirement: Path-property probe resources
Build-side hash tables, element buffers, and path result vectors SHALL be leased from the memory manager, reused across batches, and released at query close under `processor/pipeline-runtime` "Operator resource contract"; cancellation, failure, or memory denial during a build or probe SHALL publish no partial batch. Warmed probes SHALL allocate no Java object per row or element.

#### Scenario: Cancellation during probe
- **WHEN** a path-value query is cancelled during the node build side and, separately, between probe batches
- **THEN** each ends with the cancellation diagnostic, no batch is published after cancellation, and governor and lease counters return to baseline

#### Scenario: Warm probe batches
- **WHEN** a warmed path-property probe processes batches of paths of length 1 to 3, under the steady-state allocation measurement
- **THEN** allocated bytes per batch stay within the documented per-batch constant, independent of the row count and path length

### Requirement: Path values after enumeration
A path value or graph list SHALL be carried through ORDER BY, top-k, SKIP, and LIMIT as a payload, never as a key, copied through the shared nested payload store. Predicates over path values, path functions, and quantifiers in `WHERE` SHALL be evaluated after the path-property probe, over the enumerated paths; recursive comprehension predicates SHALL keep their step and node-mask placement.

#### Scenario: Ordered paths
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p, b.id ORDER BY b.id LIMIT 5` runs
- **THEN** it returns the five paths with the smallest `b.id`, each path equal to its unsorted value, under the order-by tie contract

#### Scenario: Quantifier filter
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) WHERE a.id = 0 AND all(r IN rels(p) WHERE r.w > 2) RETURN b.id, length(p)` runs
- **THEN** the result equals enumerating every walk and keeping those whose relationships all have `w > 2`, and the profile reports more enumerated than emitted paths when some fail

### Requirement: Distinct walks of a recursive extend
A `RECURSIVE_EXTEND` mapped from an extend marked with distinct walks SHALL emit each (source, destination, length) of its walk multiset at or above the lower bound exactly once, run its frontier without walk multiplicities, and print `distinct-walks` in its description; a recording, time-respecting or shortest-path extend MUST NOT carry the mark.

#### Scenario: Each level entry once
- **WHEN** a distinct-walks extend over a graph with cycles, parallel edges and self loops runs with bounds 0..2, 1..1, 1..3 and 2..3
- **THEN** its rows are exactly the distinct (source, destination, length) triples of the multiplicity walk's rows, each once

### Requirement: Weighted walks of a recursive extend
A `RECURSIVE_EXTEND` mapped from an extend marked with weighted walks SHALL store each (source, destination, length) of its walk multiset at or above the lower bound exactly once, with its walk count in a stored `INT64` column that is not an output column, and print `weighted-walks` in its description. The scan of its rows SHALL emit runs of rows with one walk count, at most one vector each, as batches whose multiplicity is that count, so every sink sees the walk multiset. A recording, time-respecting, shortest-path or limited extend MUST NOT carry the mark, and a warmed weighted extend and its scan SHALL allocate no Java object per level entry or per run.

#### Scenario: Each level entry once with its walk count
- **WHEN** a weighted-walks extend over a graph with cycles, parallel edges and self loops runs with bounds 0..2, 1..1, 1..3 and 2..3 under a result collector
- **THEN** the extend emits one row per distinct (source, destination, length) and the collected rows are exactly the multiplicity walk's rows, each as often as there are walks

### Requirement: Degree mode of a relationship scan
A relationship scan in degree mode (the `DegreeCount` alternative, no adjacency, no scan predicates, no list splitting) SHALL emit, for each bound node of its input batch whose visible degree over the scan's tables is positive, one batch whose neighbour group holds one row and whose multiplicity is the input multiplicity times that degree, and SHALL emit nothing for a bound node of degree zero. It SHALL read the degrees of one batch's bound nodes with one ranged degree read when they are nodes of one table within a span of the scan's capacity, and node by node otherwise. A product of multiplicity and degree that overflows `long` SHALL fail with an arithmetic error, never wrap. A relationship scan in degree-column mode (the `DegreeColumn` alternative, under the same conditions, with an unflat or flat bound group not flattened by the scan) SHALL instead emit each input batch once: it SHALL write every selected bound node's degree into the degree slot of the bound group, narrow the bound group's selection, in position order, to the nodes of positive degree, skip a batch none of whose nodes has one, give the neighbour group one row, keep the input multiplicity, and restore the input selection before pulling the next batch.

#### Scenario: Degrees weigh the aggregate
- **WHEN** a degree-mode scan feeds an aggregate over bound-side values
- **THEN** every aggregate counts each bound node as many times as it has visible neighbours, and nodes without neighbours contribute nothing

#### Scenario: No object per bound node
- **WHEN** a warmed degree-mode plan, and a warmed degree-column plan, runs over a graph with four times the bound nodes at the same degree
- **THEN** the worker heap bytes of an execution do not grow with the extra bound nodes beyond the per-morsel constant, and every execution leases the same number of native owners

#### Scenario: A degree column sums to the row count
- **WHEN** a degree-column scan feeds a grouped count, rewritten as a sum of its degree slot, over bound nodes with and without neighbours, at 1 and 4 workers
- **THEN** each group's count equals its count in the decoding plan, and a group whose bound nodes all have degree zero makes no row

### Requirement: To-one mode of a relationship scan
A relationship scan in to-one mode (the `ToOne` alternative: directed, no pushed relationship predicate, no degree form, read relationship properties fixed-width, Boolean or internal IDs) SHALL NOT flatten its bound group. For each input batch it SHALL write, for every selected bound node with a visible neighbour over the scan's tables, the neighbour's internal ID and the relationship's read properties into vectors of the bound group at the bound node's position, narrow the bound group's selection in place, in position order, to the bound nodes with a neighbour, skip a batch none of whose bound nodes has one, keep the input multiplicity, and restore the input selection before pulling the next batch. A bound node with more than one visible neighbour over the scan's tables SHALL fail the query with a format error naming the relationship and the node before the batch is published; the scan SHALL never drop or invent a row. The scan SHALL allocate no Java object per bound node.

#### Scenario: Neighbours written into the bound group
- **WHEN** `MATCH (m:Post:Comment)-[:postHasCreator|commentHasCreator]->(p:Person) RETURN count(*), min(m.length), max(m.length)`, a scan of a declared `MANY_ONE` table returning a relationship property with nulls, a neighbour-property filter on both ends and a to-one hop feeding a many hop run over an in-memory graph at 1 and 4 workers
- **THEN** each to-one plan's rows equal the native plan's rows as multisets, and an empty input returns no row

#### Scenario: A second neighbour fails the query
- **WHEN** a to-one scan reads a store whose `MANY_ONE` table holds a bound node with two neighbours
- **THEN** the query fails with a message saying the bound node has more than one neighbour

#### Scenario: No object per bound node
- **WHEN** a warmed to-one plan runs over a graph with four times the bound nodes
- **THEN** the worker heap bytes of an execution do not grow with the extra bound nodes beyond the per-morsel constant, and every execution leases the same number of native owners

### Requirement: Top-k boundary check at a flatten
A top-k sink worker whose first key has the boundary pre-filter SHALL offer its boundary to the operators of its pipeline worker. A flatten with a top-k boundary key SHALL, for each input batch while a boundary is offered and set, keep only the batch's selected rows whose key orders at or before the boundary under the top-k's order of its first key (ties kept), flatten only those, skip a batch that keeps none, count the dropped rows as top-k boundary rejections of the flatten, and restore its input's selection unchanged. Without an offered or set boundary it SHALL flatten every row.

#### Scenario: Rows outside the boundary never reach the joins above
- **WHEN** a marked flatten below a row-multiplying hash join probe feeds a top-k at 1 and 4 workers
- **THEN** the flatten reports rejected rows, and the query's rows equal those of the same plan without the mark, in order

### Requirement: Shortest searches end at their bound destinations
An unweighted, not time-respecting shortest-path recursive extend whose output node tables all carry output-node masks holding at most 1,024 nodes SHALL end each source's search after the level that reaches the last masked node, and otherwise run to its upper bound. When the masks hold exactly one node, the path has no node predicate and every relationship step's opposite direction is stored, it SHALL instead search each source with the bidirectional shortest search. Its rows SHALL equal those of a search that runs every level; the profile's recursive levels SHALL count the levels run, one per source plus one per level either side expands.

#### Scenario: A bound destination ends the search
- **WHEN** `MATCH (a:N {id: s}), (b:N {id: d}) MATCH (a)-[e:E* SHORTEST 1..30]->(b) RETURN length(e), count(*)` and its `ALL SHORTEST`, undirected and 3-worker forms run over a 40-node chain with seeded extra edges, for pairs at distances 1 to beyond the bound, an isolated destination and `s = d`
- **THEN** each result equals a breadth-first reference's fewest-hop length and, for `ALL SHORTEST`, its number of fewest-hop walks, no row for an unreachable or too distant destination, and a reachable pair's search reports its destination's distance plus one levels

#### Scenario: Unbound destinations run every level
- **WHEN** `MATCH (a:N {id: 0})-[e:E* SHORTEST 1..30]->(b:N) RETURN count(*)` runs over the same graph
- **THEN** the count equals the reference's reachable nodes within the bound and the search reports at least its eccentricity plus one levels

#### Scenario: A bound pair returns the reference paths from both ends
- **WHEN** `SHORTEST` and `ALL SHORTEST` patterns between two nodes bound by their keys, written in either direction and returning `length(e)`, `properties(rels(e), 'eid')` and `properties(nodes(e), 'id')`, run with 1 and 3 workers over a seeded multigraph with parallel edges and a self-loop, without a predicate, with a relationship predicate, with a node predicate, and over a relationship table stored forward only
- **THEN** `ALL SHORTEST` returns exactly a brute-force reference's fewest-hop simple paths with their element lists, `SHORTEST` one of them, and no row for an unreachable pair or `s = d`

#### Scenario: The bidirectional search reads the lists near both ends
- **WHEN** an undirected `SHORTEST` pattern runs from a hub with 40 leaves to a destination two hops away through a middle node
- **THEN** the profile reports at most 44 scanned relationships, the hub's list and the destination side's, where a one-sided search also reads every leaf's list

### Requirement: Index lookup operators degrade on a denied rebuild
A primary-key scan or secondary index scan whose index rebuild is denied when it looks its key up SHALL NOT fail: it SHALL return the rows of the plan without the index, from the storage's scan lookup, and its operator profile SHALL report index mode `SCAN` and the counters `index_rebuild_denials` (rebuilds its lookups met denied) and `index_scan_lookups` (lookups answered by scanning).

#### Scenario: Primary-key lookup during a denial
- **WHEN** a query with a rebuilt primary-key lookup runs while the `DERIVED` share is full
- **THEN** it returns the same row as with the index, and its primary-key scan reports `indexMode=SCAN`, `index_rebuild_denials=1`, and `index_scan_lookups=1`

### Requirement: Empty result source
An empty result SHALL be a source that never produces a batch. It SHALL install one vector, of the expression's layout, at the data position of every expression in scope of the plan it replaced, so that every operator above it (a projection, an aggregate, a hash join probing on a carried node) finds the vectors it reads, and the pipeline ends with no row.

#### Scenario: A join probes over an empty result
- **WHEN** `MATCH (w:A) WITH w WHERE false MATCH (w)-[:E]->(b:A) RETURN b.id` runs, its probe side an empty result that carries `w`, in every execution mode with 1 and 4 workers
- **THEN** it returns no row and no operator fails
