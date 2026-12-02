# Spec Delta

## MODIFIED Requirements

### Requirement: Recursive extend results
A recursive extend SHALL produce one row per path that its pattern matches, with the bound node ID, the neighbour node ID and the path length, as native does with path tracking off. With path tracking on, each row SHALL also carry the path's intermediate node IDs and relationship IDs in pattern order. The multiset of rows SHALL equal native's for every bound, direction, semantic, predicate and table set the binder admits, except for a time-respecting extend marked with a distinct result form, whose query result SHALL equal native's. A dependent pipeline SHALL read the rows through a factorized-table scan.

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

#### Scenario: Marked extends keep query results
- **WHEN** c01 and c03 run with their extends marked distinct-sources and distinct-endpoints
- **THEN** the extends emit fewer rows than walks, and both query results equal native's

### Requirement: Recursive extend sources
A recursive extend SHALL run one search per source node, in ascending table and offset order; a time-respecting extend SHALL run its sources in batches in that order. Its sources SHALL be the visible nodes of its bound node tables, restricted to its input-node mask when it has one. A deleted node MUST NOT be a source.

#### Scenario: Input mask restricts sources
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN count(*)` runs with build-to-probe SIP
- **THEN** the profile reports exactly one source run

#### Scenario: Deleted source with zero lower bound
- **WHEN** a `*0..1` pattern runs over a node table with a deleted node
- **THEN** the deleted node produces no row, not even the length-0 row

#### Scenario: Batched sources honour the input mask
- **WHEN** c03 (`a.id < 1000`) runs with build-to-probe SIP over a graph with more accounts than one batch
- **THEN** the profile reports exactly one source run per account with `id < 1000`, and the source batches that hold them

### Requirement: Recursive extend with step state
A `RECURSIVE_EXTEND` with an applied time-respecting condition SHALL run its sources in batches through the state-carrying search on the coordinator, emit each passing level entry at or above the lower bound once per walk, or once when the extend is marked with a distinct result form, keep the input and output masks and the limit, and lease its level buffers from the execution's governor.

#### Scenario: Limit completes early
- **WHEN** a rewritten query has `LIMIT 5`
- **THEN** it returns 5 rows

#### Scenario: Cancellation reaches every level
- **WHEN** the stop signal is set before a level is computed
- **THEN** the search returns without the level

#### Scenario: Limit with batched sources
- **WHEN** a rewritten query whose extend carries limit 5 runs from more sources than one batch holds
- **THEN** it returns 5 rows and starts no further source batch after the limit is reached
