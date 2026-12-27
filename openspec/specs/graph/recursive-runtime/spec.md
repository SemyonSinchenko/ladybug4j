# recursive-runtime Specification

## Purpose

The frontier runtime that recursive relationship patterns and shortest paths run on: level-synchronous expansion over adjacency, frontiers, per-node primitive state, edge-step and state-tuple hooks, parent recording, and path enumeration.

## Requirements

### Requirement: Level-synchronous expansion
A run SHALL start from source entries at level 0; level `L + 1` SHALL hold the targets of the edges, over the run's relationship steps, that leave an entry of the complete level `L` and pass the edge step. Under walk activation every such target enters; under first-visit activation only a target no earlier level reached. A run SHALL end when a level is empty, at its maximum level, or on a stop request.

#### Scenario: BFS levels against a reference
- **WHEN** a first-visit run starts from one node of a small seeded directed graph with cycles, a self-loop and an unreachable component
- **THEN** every reached node's level equals the level a plain-Java reference BFS computes, and unreachable nodes are never reported

#### Scenario: Maximum level and empty level
- **WHEN** a run with maximum level 2 starts on a path graph `0 → 1 → 2 → 3`, and a run with maximum level 30 starts from a node without outgoing edges
- **THEN** the first reports levels 0, 1 and 2, never expands level 2, and never reports node 3; the second reports level 0 only and dispatches no level work

#### Scenario: Walk and first-visit activation
- **WHEN** a walk run and a first-visit run with maximum level 3 start from node 0 of the cycle `0 → 1 → 0`
- **THEN** the walk run's levels 0 to 3 contain {0}, {1}, {0} and {1}, and the first-visit run's levels 0 and 1 contain {0} and {1} before it ends at an empty level 2

### Requirement: Walk multiplicity
When a run tracks multiplicity, every entry SHALL carry the number of distinct walks of its level's length that reach it from the sources; a source's multiplicity is the value it was started with. Multiplicities SHALL add exactly, and a sum beyond the signed 64-bit range SHALL fail the run with a stable overflow diagnostic instead of wrapping.

#### Scenario: Multiplicities match matrix powers
- **WHEN** a walk run with multiplicity starts from one node of a seeded multigraph with parallel edges and cycles
- **THEN** each level's multiplicities equal the corresponding row of the adjacency-matrix power computed by a plain-Java reference

#### Scenario: Multiplicity overflow
- **WHEN** a walk run over a graph whose walk counts pass `Long.MAX_VALUE` within the maximum level
- **THEN** the run fails with the overflow diagnostic and returns no level after the overflowing one

### Requirement: Sparse and dense frontiers
A level SHALL be a sparse entry list while at most the sparse threshold (default 1,000 entries), else a dense per-table bitmap; the switch to dense is one-way per run, and the representation SHALL NOT change any level, multiplicity, or state. A sparse level SHALL cost time proportional to its entries, edges, and contributions, never scanning or clearing bitmap words; the bitmap is built only at the switch and reset between runs only if used.

#### Scenario: Frontier switching
- **WHEN** the same run is executed with threshold 1000, with threshold 0 and with a threshold above the node count, on a graph whose levels grow from 1 to more than 1000 entries
- **THEN** all three report identical levels, multiplicities and states, and the profile reports exactly one switch to dense for the first run, a dense run from the start for the second, and no switch for the third

#### Scenario: Sparse search on a large table
- **WHEN** runs whose levels never exceed the threshold execute on node tables of 1 000 and 1 000 000 nodes with the same reachable subgraph
- **THEN** the bitmap words read or written per run, reported by a test counter, are zero on both tables, and the two tables report identical levels

### Requirement: Run setup proportional to the walk
A run's per-node stamps, visited epochs and parent epochs SHALL be zeroed one page of 512 offsets at a time, on the first touch of a node in that page, so that runs that never expand bottom-up zero, and fault in, only the pages of the nodes they reach; a run that may expand bottom-up SHALL zero every page first, since it reads every node. Multiplicities, states and parent heads are written before they are read and are never zeroed. A recursive extend whose bound table has a semi mask SHALL enumerate its sources by jumping from one masked offset to the next, not by testing every offset of the table.

#### Scenario: One source over a large table
- **WHEN** sparse runs reaching nodes 0, 1 and 2 execute three times on node tables of 1,000 and 1,000,000 nodes
- **THEN** each runtime has zeroed exactly one page, reported by a test counter, and the two tables report identical levels

### Requirement: Morsel dispatch and deterministic results
A dense level SHALL be expanded in morsels of aligned node-offset ranges of one node table, every active entry by exactly one morsel; current default morsel size `max(512, maxOffset / max(128, workers²))`, rounded up to a multiple of 64. The entries, multiplicities, and states of every level SHALL depend only on the graph, sources, and settings, never on workers, morsel assignment, or timing; state combination SHALL be order-independent.

#### Scenario: Exact-once expansion
- **WHEN** a dense level over two node tables with a partial final morsel is expanded with one, two and many workers
- **THEN** every active entry is expanded exactly once in each run, and every run reports the same next level

#### Scenario: Worker count does not change results
- **WHEN** one seeded run with multiplicity and one state slot is executed with 1, 2 and 8 workers, ten times each
- **THEN** every execution reports byte-identical levels, multiplicities and states

### Requirement: Multiple node and relationship tables
A run SHALL range over several node tables and several relationship steps. A step names a relationship table, a direction, and its source and target node tables. Every entry SHALL carry its node table ID. A step in both directions SHALL expand forward and backward edges.

#### Scenario: Two relationship tables across three node tables
- **WHEN** a run over `City -[CityIn]-> State` and `State -[StateIn]-> Country` starts from one city with maximum level 2
- **THEN** level 1 holds the city's state and level 2 the state's country, each with its own table ID

#### Scenario: Both directions
- **WHEN** a run in both directions starts from a node with one incoming and one outgoing edge
- **THEN** level 1 contains both neighbours

### Requirement: Fixed-width state tuples
A run MAY give each entry a state tuple of zero to four 64-bit slots in primitive struct-of-arrays buffers. Each slot of a target SHALL be carried from the expanding entry or read from a fixed-width relationship property of the edge. When several edges reach the same target in one level, each slot SHALL combine by its declared rule, minimum or maximum; a null edge value SHALL leave that contribution out.

#### Scenario: Last-edge value carried by the state
- **WHEN** a first-visit run with one slot read from relationship property `ts` and combined by minimum starts on a graph where two edges reach node 5 at level 1 with `ts` 7 and 3
- **THEN** node 5's slot at level 1 is 3

#### Scenario: Carried slot
- **WHEN** a slot is declared as carried and the source starts with value 42
- **THEN** every entry reached from that source carries 42 at every level

### Requirement: Edge-step hook
A run MAY carry one edge step, called once per neighbour batch before targets are recorded, seeing the batch's relationship property columns, the target IDs, and one column per state slot with the expanding entry's state. It SHALL refine the batch selection in place; an edge it deselects or yields null for is skipped. A run without an edge step SHALL make no call, and without state slots SHALL reserve, add, and copy no state, decided per batch or level, never per edge.

#### Scenario: Relationship-property predicate
- **WHEN** a run carries an edge step `weight > 5` evaluated by the build-time interpreter kernels, over edges with weights 3, 6, null and 9
- **THEN** only the edges with weights 6 and 9 reach the next level, and the result equals a reference that filters edges before a plain BFS

#### Scenario: Predicate over entry state
- **WHEN** an edge step keeps only edges whose `ts` is at least the expanding entry's slot 0
- **THEN** the run reports exactly the time-respecting reachable set that a plain-Java reference computes

#### Scenario: Step failure
- **WHEN** the edge step fails on a neighbour batch
- **THEN** the run fails with that error, no later level is reported, and every buffer of the run is released

#### Scenario: No hook, no state
- **WHEN** a run without edge step and without state slots expands a level of 100 000 edges
- **THEN** the profile reports zero edge-step calls and zero reserved state bytes, and every neighbour batch holds only the target-ID column and the projected relationship columns

### Requirement: Run state leased from execution memory
Per-node state, frontier, contribution, and neighbour-batch buffers of a run SHALL be leased through the query's governor from `EXECUTION`, for node tables of any size the query limit admits, per-node state above the allocator's chunk size included. Buffers SHALL be reserved before use and grow geometrically; a denied reservation SHALL fail the run with the managed memory error, never an internal error. Every lease SHALL be released when the run's owner closes, on every outcome.

#### Scenario: Denial during growth
- **WHEN** a run's contribution buffer must grow past a query memory limit
- **THEN** the run fails with the managed memory error, and after cleanup the governor's outstanding bytes return to their value before the run

#### Scenario: One million nodes
- **WHEN** a walk-multiplicity recursive run starts over a node table with 1,000,000 offsets
- **THEN** its 24,250,000-byte per-node state is leased through the governor and the run completes with the same levels as over a smaller table with the same edges

### Requirement: Repeated runs reuse their buffers
One runtime instance SHALL execute any number of consecutive runs, one search per source, and a run SHALL NOT be affected by an earlier run's entries, multiplicities, or states. A buffer SHALL grow only when a run needs more than its capacity, and then geometrically. A worker's contribution capacity SHALL depend only on the contributions that worker received.

#### Scenario: Independent consecutive runs
- **WHEN** 1000 runs from different sources execute on one runtime instance, and the same sparse run is repeated 1000 times
- **THEN** each run's levels equal those of a fresh instance, and no native allocation happens after the first repeated run

#### Scenario: Dense capacity follows each worker's own share
- **WHEN** a dense run with 4 workers is repeated 100 times
- **THEN** each worker's contribution capacity per partition is at most twice the largest number of contributions that worker received for that partition in one level, with a floor of 64 entries

### Requirement: Stop requests reach every iteration
A run SHALL observe a stop request at least before each level, once per morsel, and once per neighbour batch. After observing it, the run SHALL record no further entry, report no further level, and end within one neighbour batch of work per worker.

#### Scenario: Stop mid-level
- **WHEN** a stop is requested while a dense level of a long-running expansion is half done
- **THEN** every worker ends after at most its current neighbour batch, and the partial level is never reported

### Requirement: Parent recording
A run MAY record parents: for every entry of level `L + 1`, one record per passing edge from level `L` (parent entry, relationship ID, level), listed by descending level. Under first-visit activation a node SHALL record all edges of the level that first reaches it, except at a level expanded bottom-up, where it SHALL record exactly one such edge. Records SHALL live in primitive `EXECUTION` buffers, reused across runs and released when the runtime closes. A run MAY restrict expansion above the sources to a node mask; nodes outside it are still reached and recorded.

#### Scenario: Parents of a diamond
- **WHEN** a walk run with parent recording starts from node 0 of the graph `0 → 1`, `0 → 2`, `1 → 3`, `2 → 3`, and is repeated 1000 times on one runtime instance
- **THEN** node 3 has two level-2 records, with parents 1 and 2 and the IDs of their edges, nodes 1 and 2 have one level-1 record each, and no native allocation happens after the first run, every run enumerating the same paths

#### Scenario: First-visit parents
- **WHEN** a first-visit run with parent recording starts from node 0 of the diamond plus the edge `3 → 1`
- **THEN** node 3 keeps both level-2 records and node 1 only its level-1 record

### Requirement: Path enumeration
After a parent-recording run, the runtime SHALL enumerate per reached destination every walk from the source within the length bounds by following parent records to level 0; a lower bound of 0 adds one length-0 path. Each path is reported once, as destination and length, on request with intermediate nodes `v1 … v(L-1)` and relationships `e1 … eL`. A path-node mask SHALL keep only paths whose intermediate nodes it holds; a destination outside the output-node mask reports no path.

#### Scenario: Walk count and zero lower bound
- **WHEN** paths of length 1..3, and of length 0..2, are enumerated from node 0 of the cycle `0 → 1 → 0`
- **THEN** the first reports exactly: to 1 with length 1, to 0 with length 2, to 1 with length 3; the second adds exactly one length-0 path to node 0

#### Scenario: Enumeration equals multiplicity
- **WHEN** a seeded multigraph is run once with walk multiplicity and once with parent recording, with the same bounds
- **THEN** for every destination and length, the number of enumerated paths equals the level's multiplicity

#### Scenario: Path elements
- **WHEN** paths of length 1..3 are enumerated with path elements from node 0 of `0 → 1` (edge a), `1 → 2` (edge b), `2 → 1` (edge c)
- **THEN** the reported paths are (dst 1, nodes [], rels [a]), (dst 2, nodes [1], rels [a, b]) and (dst 1, nodes [1, 2], rels [a, b, c]), and a length-0 path, when the bounds allow it, has no nodes and no rels

#### Scenario: Path node and output masks
- **WHEN** paths of length 1..2 are enumerated on `0 → 1 → 2` with a path-node mask holding only nodes 0 and 2, and again with an output-node mask holding only node 2
- **THEN** the first reports the length-1 path to node 1 but not the length-2 path through it, and the second only paths ending at node 2

### Requirement: Enumeration in batches
Enumeration SHALL fill caller-owned batches of destination IDs and lengths, and on request LIST(INTERNAL_ID) rows of intermediate node and relationship IDs, resuming where the previous batch ended. It SHALL allocate no object per path or parent record, use primitive stacks bounded by the upper bound, observe stop requests once per batch, and stop after a caller-given number of paths. Element lists SHALL grow under the governor with checked arithmetic and be reused across batches and runs.

#### Scenario: Resumed enumeration
- **WHEN** 10 000 paths of length up to 4 are enumerated into batches of 2048, with and without path elements
- **THEN** five batches report them, the concatenation equals a single unbounded enumeration and, for elements, a plain-Java reference, element vectors are reused across batches, and allocated bytes after warm-up stay within the per-job constant

#### Scenario: Path limit
- **WHEN** enumeration is asked to stop after 5 paths
- **THEN** exactly 5 paths are reported and the enumeration reports that it ended at the limit

### Requirement: GQL path semantics at enumeration
Enumeration SHALL keep a path `v0 … vL` with edges `e1 … eL` only if it passes its semantic: walk keeps every path; trail rejects a repeated relationship ID; acyclic, as GQL `ACYCLIC` defines it, rejects any two equal nodes among `v0 … vL`, end nodes included, so a length-0 path is acyclic and a path through a self-loop is not. Path elements SHALL be reported for the same paths in the same order as enumeration without elements, under every semantic and mask.

#### Scenario: Trail and acyclic counts on small graphs
- **WHEN** paths from one node are enumerated on the two-cycle with trail 1..3, the three-cycle with acyclic 3..3 and 1..3, and the complete four-node `knows` graph with trail 3..3 and acyclic 3..3 and 4..4
- **THEN** the trail counts are 2 and 24, the acyclic counts are 0 and 2 on the three-cycle and 6 and 0 on the complete graph

#### Scenario: Acyclic against a reference
- **WHEN** acyclic paths are enumerated on seeded multigraphs with cycles, self-loops and parallel edges, forward, backward and in both directions, with bounds 0..U and 1..U for U from 1 to 4, and with one and four workers
- **THEN** the reported paths equal those of a plain-Java reference that enumerates every walk and keeps those whose nodes are pairwise distinct

#### Scenario: Self-loop is not acyclic
- **WHEN** acyclic paths of length 1..4 are enumerated from node 0 of the graph `0 → 1`, `1 → 1`, `1 → 2` with 1, 2 and 8 workers
- **THEN** only the length-1 path to node 1 and the length-2 path to node 2 are reported, in every run

#### Scenario: Elements follow the semantic
- **WHEN** trail and acyclic paths of length 1..4 are enumerated with and without path elements on a seeded graph with cycles
- **THEN** both runs report the same destinations and lengths in the same order, and every reported element list passes the trail rule or the acyclic rule

### Requirement: Weighted shortest search
The weighted shortest search SHALL find, per source, the lowest total weight over every path of at most its maximum level's hops to each destination, and with all paths every such path that visits no node twice, otherwise one. It SHALL relax level by level, keeping per node a level's lowest candidate when it is lower than every cost the node reached in fewer hops, or equal under all paths. Kept states SHALL record parent edges for path rebuilding, in governor-leased buffers grown geometrically.

#### Scenario: Exact under the hop bound
- **WHEN** a destination's cheapest path has more hops than the maximum level and a costlier path fits
- **THEN** the search returns the costlier path's cost, the lowest within the bound

### Requirement: Bottom-up levels
A first-visit run without multiplicity, state slots or edge step, whose every relationship step scans both directions, MAY expand a level bottom-up: every node no earlier level reached scans its own lists and takes the first neighbour, in scan order, that is an entry of the level and may expand under the run's node mask, as its one parent. The runtime SHALL choose the direction per level from exact counts: bottom-up when the list entries of the unvisited nodes plus their number are fewer than the list entries of the level's entries, each from per-node degrees summed over the scans leaving the node; top-down otherwise, and always when the caller chose top-down. Levels, their order and the run's reachable set SHALL be the same in both directions; a single shortest-path search without every tied path SHALL use the per-level choice, and a search for every tied shortest path SHALL expand top-down.

#### Scenario: Bottom-up levels equal top-down levels
- **WHEN** first-visit runs over both directions of a seeded random multigraph with self-loops, a hub graph and a two-component graph run top-down, with the per-level choice and with every level bottom-up, with and without parent recording, sparse thresholds 0 and 1000, and 1 and 4 workers, and once more with a node mask
- **THEN** every run reports the levels of the top-down run, every enumerated destination has the top-down shortest length, every parent record names an edge between the node and an entry of the previous level, and a node of a bottom-up level has one record

#### Scenario: The per-level choice goes bottom-up on a dense level
- **WHEN** a run with the per-level choice starts from the hub of a 3,000-node star whose second level holds nearly every node
- **THEN** at least one level expands bottom-up

#### Scenario: Runs that cannot go bottom-up stay top-down
- **WHEN** every level is asked to expand bottom-up in a first-visit run over one direction of a relationship table
- **THEN** no level expands bottom-up

#### Scenario: Bottom-up runs allocate per run, not per node
- **WHEN** forced bottom-up runs with parent recording repeat over stars of 600 and 6,000 nodes with 2 workers
- **THEN** each run's heap allocation stays within the per-job dispatch allowance, and the two graph sizes allocate the same within the object tolerance

#### Scenario: Undirected single shortest paths keep their lengths
- **WHEN** undirected `SHORTEST 1..4` queries, with and without a node predicate, run at 1 and 3 workers
- **THEN** each source and destination appears once with the length of a plain-Java reference's shortest paths

### Requirement: Bidirectional shortest search
The bidirectional shortest search SHALL find the fewest-hop paths of at most its maximum level's hops from one source node to one destination node: a forward side expands from the source over the graph's steps and a backward side from the destination over the same steps in their opposite stored directions, each round expanding the side with fewer frontier nodes by one level. A node first reached in a level SHALL record that level's parent edges, every one under all paths and the first one otherwise. The first round that reaches a node of the other side SHALL end the search with every such meeting node; paths SHALL be rebuilt from both sides' records with intermediate nodes and relationships in source-to-destination order, or the reverse on request. Equal source and destination, a distance above the maximum level or an exhausted side SHALL give no path. Marks SHALL be reused across runs by epoch, and records SHALL live in governor-leased buffers grown geometrically.

#### Scenario: Fewest-hop paths of every pair
- **WHEN** the search runs for every ordered pair of seeded directed and undirected multigraphs with parallel edges, self-loops and unreachable nodes, with maximum levels 2 and 10, with and without all paths, filling three paths per batch
- **THEN** all paths returns exactly a brute-force reference's fewest-hop simple paths, node and relationship sequences, and one path otherwise is one of them

#### Scenario: A chain is searched from both ends
- **WHEN** an undirected 200-node chain is searched between nodes 100 and 110
- **THEN** the run returns one path, reports 11 levels and scans at most 40 relationships
