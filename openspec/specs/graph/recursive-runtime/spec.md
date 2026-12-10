# recursive-runtime Specification

## Purpose

The minimal frontier runtime that recursive relationship patterns and shortest paths run on: frontiers, level-synchronous expansion over CSR, per-node primitive state, and the edge-step and state-tuple hooks that later state-carrying expansion attaches to.

## Requirements

### Requirement: Level-synchronous expansion
A run SHALL start from a set of source entries at level 0. Level `L + 1` SHALL consist of the targets of the edges, over the run's relationship steps, that leave an entry of level `L` and pass the edge step. Level `L + 1` SHALL be computed only from the complete level `L`. A run SHALL end when a level is empty, when the run's maximum level is reached, or when a stop is requested.

#### Scenario: BFS levels against a reference
- **WHEN** a first-visit run starts from one node of a small seeded directed graph with cycles, a self-loop and an unreachable component
- **THEN** every reached node's level equals the level a plain-Java reference BFS computes, and unreachable nodes are never reported

#### Scenario: Maximum level
- **WHEN** a run with maximum level 2 starts on a path graph `0 → 1 → 2 → 3`
- **THEN** it reports levels 0, 1 and 2, never expands level 2, and node 3 is not reported

#### Scenario: Empty level ends the run
- **WHEN** a run starts from a node without outgoing edges and maximum level 30
- **THEN** it reports level 0 only and ends without dispatching any level work

### Requirement: Activation policies
A run SHALL use one of two activation policies. Under walk activation, every target of a passing edge SHALL enter the next level, whether or not it was reached before. Under first-visit activation, a target SHALL enter the next level only when no earlier level of the same run reached it.

#### Scenario: Walk re-enters visited nodes
- **WHEN** a walk run with maximum level 3 starts from node 0 of the cycle `0 → 1 → 0`
- **THEN** levels 0, 1, 2 and 3 contain nodes {0}, {1}, {0} and {1}

#### Scenario: First visit does not re-enter
- **WHEN** a first-visit run with maximum level 3 starts from node 0 of the cycle `0 → 1 → 0`
- **THEN** levels 0 and 1 contain {0} and {1}, and the run ends because level 2 is empty

### Requirement: Walk multiplicity
When a run tracks multiplicity, every entry SHALL carry the number of distinct walks of its level's length that reach it from the sources. A source's multiplicity is the value it was started with. Multiplicities SHALL add exactly. A sum that exceeds the signed 64-bit range SHALL fail the run with a stable overflow diagnostic instead of wrapping.

#### Scenario: Multiplicities match matrix powers
- **WHEN** a walk run with multiplicity starts from one node of a seeded multigraph with parallel edges and cycles
- **THEN** each level's multiplicities equal the corresponding row of the adjacency-matrix power computed by a plain-Java reference

#### Scenario: Multiplicity overflow
- **WHEN** a walk run over a graph whose walk counts pass `Long.MAX_VALUE` within the maximum level
- **THEN** the run fails with the overflow diagnostic and returns no level after the overflowing one

### Requirement: Sparse and dense frontiers
A level SHALL be held as a sparse list of entries while its size is at most the sparse threshold, and as a dense per-table bitmap otherwise. The default threshold SHALL be 1000 entries, as native `sparse_frontier_threshold`. Within one run, the switch to dense SHALL be one-way, as in native. The representation SHALL NOT change any reported level, multiplicity or state.

#### Scenario: Frontier switching
- **WHEN** the same run is executed with threshold 1000, with threshold 0 and with a threshold above the node count, on a graph whose levels grow from 1 to more than 1000 entries
- **THEN** all three report identical levels, multiplicities and states, and the profile reports exactly one switch to dense for the first run, a dense run from the start for the second, and no switch for the third

### Requirement: Morsel dispatch over node ranges
A dense level SHALL be expanded in morsels of aligned node-offset ranges of one node table. Morsel size SHALL follow native `FrontierMorselDispatcher`: `max(512, maxOffset / max(128, workers²))`, rounded up to a multiple of 64. Every active entry of the level SHALL be expanded by exactly one morsel.

#### Scenario: Exact-once expansion
- **WHEN** a dense level over two node tables with a partial final morsel is expanded with one, two and many workers
- **THEN** every active entry is expanded exactly once in each run, and every run reports the same next level

### Requirement: Deterministic results under parallelism
The entries, multiplicities and states of every level SHALL depend only on the graph, the sources and the run's settings. They SHALL NOT depend on worker count, morsel assignment or thread timing. State combination SHALL use only order-independent rules.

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
A run MAY give each entry a state tuple of zero to four 64-bit slots, held in primitive struct-of-arrays buffers. Each slot of a target SHALL be either carried from the expanding entry or read from a fixed-width relationship property of the edge. When several edges reach the same target in one level, each slot SHALL combine by its declared rule, minimum or maximum. A null edge value SHALL leave that contribution out.

#### Scenario: Last-edge value carried by the state
- **WHEN** a first-visit run with one slot read from relationship property `ts` and combined by minimum starts on a graph where two edges reach node 5 at level 1 with `ts` 7 and 3
- **THEN** node 5's slot at level 1 is 3

#### Scenario: Carried slot
- **WHEN** a slot is declared as carried and the source starts with value 42
- **THEN** every entry reached from that source carries 42 at every level

### Requirement: Edge-step hook
A run MAY carry one edge step. It SHALL be called once per neighbour batch, before targets are recorded. It SHALL see the batch's relationship property columns, the target IDs, and one column per state slot holding the expanding entry's state for each edge. It SHALL refine the batch selection in place. An edge it deselects, or for which it yields null, SHALL be skipped.

#### Scenario: Relationship-property predicate
- **WHEN** a run carries an edge step `weight > 5` evaluated by the build-time interpreter kernels, over edges with weights 3, 6, null and 9
- **THEN** only the edges with weights 6 and 9 reach the next level, and the result equals a reference that filters edges before a plain BFS

#### Scenario: Predicate over entry state
- **WHEN** an edge step keeps only edges whose `ts` is at least the expanding entry's slot 0
- **THEN** the run reports exactly the time-respecting reachable set that a plain-Java reference computes

#### Scenario: Step failure
- **WHEN** the edge step fails on a neighbour batch
- **THEN** the run fails with that error, no later level is reported, and every buffer of the run is released

### Requirement: Unused hooks cost nothing
A run without an edge step SHALL make no edge-step call. A run without state slots SHALL reserve no state buffer, add no state column to a neighbour batch, and copy no state. The choice SHALL be made once per neighbour batch or per level, never per edge.

#### Scenario: No hook, no state
- **WHEN** a run without edge step and without state slots expands a level of 100 000 edges
- **THEN** the profile reports zero edge-step calls and zero reserved state bytes, and every neighbour batch holds only the target-ID column and the projected relationship columns

### Requirement: Run state leased from execution memory
Per-node state, frontier buffers, contribution buffers and neighbour batches of a run SHALL be leased through the query's memory governor from the `EXECUTION` pool. Buffers SHALL be reserved before use and grow geometrically. A denied reservation SHALL fail the run with the managed memory error. Every lease SHALL be released when the run's owner closes, on success, failure and cancellation.

#### Scenario: Denial during growth
- **WHEN** a run's contribution buffer must grow past a query memory limit
- **THEN** the run fails with the managed memory error, and after cleanup the governor's outstanding bytes return to their value before the run

### Requirement: Per-node state of large node tables
A recursive run's per-node state SHALL be leased for node tables of any size the query memory limit admits, including per-node state larger than the allocator's chunk size, and a run that the limit admits SHALL NOT fail with an internal error.

#### Scenario: One million nodes
- **WHEN** a walk-multiplicity recursive run starts over a node table with 1,000,000 offsets
- **THEN** its 24,250,000-byte per-node state is leased through the governor and the run completes with the same levels as over a smaller table with the same edges

### Requirement: Repeated runs reuse their buffers
One runtime instance SHALL execute any number of consecutive runs, as native runs one search per source. A run SHALL NOT be affected by an earlier run's entries, multiplicities or states. Buffers SHALL be reused: a buffer grows only when a run needs more than its capacity, and then geometrically. A worker's contribution capacity SHALL depend only on contributions that worker received, never on other workers' shares.

#### Scenario: Independent consecutive runs
- **WHEN** 1000 runs from different sources execute on one runtime instance
- **THEN** each run's levels equal those of a fresh instance

#### Scenario: Inline runs stop allocating
- **WHEN** the same sparse run is repeated 1000 times on one runtime instance
- **THEN** no native allocation happens after the first run

#### Scenario: Dense capacity follows each worker's own share
- **WHEN** a dense run with 4 workers is repeated 100 times
- **THEN** each worker's contribution capacity per partition is at most twice the largest number of contributions that worker received for that partition in one level, with a floor of 64 entries

### Requirement: Sparse levels cost what they contain
A sparse level SHALL cost time proportional to its entries, their edges and their contributions. It SHALL NOT scan or clear the dense bitmap words of a node table. Building the dense bitmap SHALL happen only when the run switches to dense. Resetting between runs SHALL clear dense bitmap words only if the earlier run used them.

#### Scenario: Sparse search on a large table
- **WHEN** runs whose levels never exceed the threshold execute on node tables of 1 000 and 1 000 000 nodes with the same reachable subgraph
- **THEN** the bitmap words read or written per run, reported by a test counter, are zero on both tables, and the two tables report identical levels

### Requirement: No per-node or per-edge objects
Expanding, recording and reporting entries SHALL allocate no Java object per node, entry or edge. The runtime's own code SHALL allocate no heap per neighbour batch. Per job it MAY allocate at most a documented constant. The relationship scan it borrows MAY allocate only the per-batch shell allowed by the storage `CSR steady-state allocation budget`, at most `DataChunkPool.borrowShellBudgetBytes` of the neighbour batch.

#### Scenario: Steady-state level allocation
- **WHEN** a warmed runtime executes the same run on a hub with 10 000 and with 100 000 edges, under the steady-state allocation measurement
- **THEN** allocated bytes are at most the per-job constant times the jobs, plus the neighbour batches times the per-batch shell allowance

#### Scenario: Batch size does not change per-batch allocation
- **WHEN** the same number of neighbour batches is produced once with 1 edge per batch and once with full 2048-edge batches
- **THEN** allocated bytes per batch with full batches exceed those with 1-edge batches by at most 64 bytes

### Requirement: Stop requests reach every iteration
A run SHALL observe a stop request at least before each level, once per morsel, and once per neighbour batch. After observing it, the run SHALL record no further entry, report no further level, and end within one neighbour batch of work per worker.

#### Scenario: Stop mid-level
- **WHEN** a stop is requested while a dense level of a long-running expansion is half done
- **THEN** every worker ends after at most its current neighbour batch, and the partial level is never reported

### Requirement: Parent recording
A run MAY record parents. It SHALL then keep, for every entry of level `L + 1`, one parent record per passing edge that reached it from level `L`: the parent entry, the edge's relationship ID and the level. Under first-visit activation a node SHALL record only the edges of the level that first reaches it, all of them: the parents of its shortest paths. A node's records SHALL be listed by descending level. Records SHALL live in primitive buffers leased from `EXECUTION`, reused across runs and released when the runtime closes. A run MAY restrict expansion above the sources to the nodes of a mask; a node outside it is still reached and recorded.

#### Scenario: Parents of a diamond
- **WHEN** a walk run with parent recording starts from node 0 of the graph `0 → 1`, `0 → 2`, `1 → 3`, `2 → 3`
- **THEN** node 3 has two level-2 records, with parents 1 and 2 and the IDs of their edges, and nodes 1 and 2 have one level-1 record each

#### Scenario: Parent buffers are reused
- **WHEN** the same parent-recording run is repeated 1000 times on one runtime instance
- **THEN** no native allocation happens after the first run, and every run enumerates the same paths

#### Scenario: First-visit parents
- **WHEN** a first-visit run with parent recording starts from node 0 of the diamond plus the edge `3 → 1`
- **THEN** node 3 keeps both level-2 records and node 1 only its level-1 record

### Requirement: Path enumeration
After a parent-recording run, the runtime SHALL enumerate, for each reached destination, every walk from the source whose length lies within the bounds, by following parent records back to level 0. A lower bound of 0 SHALL add exactly one length-0 path from the source to itself. Each path SHALL be reported once, as its destination and length, and, when the caller asks for path elements, as its intermediate node IDs `v1 … v(L-1)` and relationship IDs `e1 … eL` in source-to-destination order.

#### Scenario: Walk count
- **WHEN** paths of length 1..3 are enumerated from node 0 of the cycle `0 → 1 → 0`
- **THEN** exactly three paths are reported: to 1 with length 1, to 0 with length 2, and to 1 with length 3

#### Scenario: Zero lower bound
- **WHEN** paths of length 0..2 are enumerated from node 0 of the cycle `0 → 1 → 0`
- **THEN** exactly one length-0 path to node 0 is reported, besides the length-1 and length-2 paths

#### Scenario: Enumeration equals multiplicity
- **WHEN** a seeded multigraph is run once with walk multiplicity and once with parent recording, with the same bounds
- **THEN** for every destination and length, the number of enumerated paths equals the level's multiplicity

#### Scenario: Path elements
- **WHEN** paths of length 1..3 are enumerated with path elements from node 0 of `0 → 1` (edge a), `1 → 2` (edge b), `2 → 1` (edge c)
- **THEN** the reported paths are (dst 1, nodes [], rels [a]), (dst 2, nodes [1], rels [a, b]) and (dst 1, nodes [1, 2], rels [a, b, c]), and a length-0 path, when the bounds allow it, has no nodes and no rels

### Requirement: Path node and output masks
Enumeration MAY take a path-node mask and an output-node mask. A path SHALL be kept only if every intermediate node `v1 … v(L-1)` is in the path-node mask; the source and the destination are never tested against it. A destination outside the output-node mask SHALL report no path.

#### Scenario: Intermediate nodes only
- **WHEN** paths of length 1..2 are enumerated on `0 → 1 → 2` with a path-node mask that holds only nodes 0 and 2
- **THEN** the length-1 path to node 1 is reported and the length-2 path through node 1 is not

#### Scenario: Output mask
- **WHEN** the same run has an output-node mask that holds only node 2
- **THEN** only paths ending at node 2 are reported

### Requirement: Enumeration in batches
Enumeration SHALL fill caller-owned batches of destination IDs and lengths, and when asked, LIST(INTERNAL_ID) rows of intermediate node IDs and relationship IDs, and resume where the previous batch ended. It SHALL allocate no Java object per path or per parent record, use primitive stacks bounded by the upper bound, observe stop requests once per batch, and stop after a caller-given number of paths.

#### Scenario: Resumed enumeration
- **WHEN** 10 000 paths are enumerated into batches of 2048
- **THEN** five batches report them, the concatenation equals a single unbounded enumeration, and allocated bytes after warm-up stay within the per-job constant

#### Scenario: Path limit
- **WHEN** enumeration is asked to stop after 5 paths
- **THEN** exactly 5 paths are reported and the enumeration reports that it ended at the limit

#### Scenario: Resumed enumeration with path elements
- **WHEN** 10 000 paths of length up to 4 are enumerated with path elements into batches of 2048
- **THEN** the concatenated element lists equal those of a single unbounded enumeration and of a plain-Java reference, the element vectors are reused across batches, and allocated bytes after warm-up stay within the per-job constant

### Requirement: Path element order and semantics
Path elements SHALL be reported for the same paths, in the same order, as enumeration without elements, under walk, trail and acyclic semantics and with path-node and output-node masks. Element list capacity SHALL grow under the memory governor with checked size arithmetic, and SHALL be reused across batches and runs.

#### Scenario: Elements follow the semantic
- **WHEN** trail and acyclic paths of length 1..4 are enumerated with and without path elements on a seeded graph with cycles
- **THEN** both runs report the same destinations and lengths in the same order, and every reported element list passes the trail rule or the acyclic rule (no two of `v0 … vL` equal, the end nodes included)

### Requirement: GQL path semantics at enumeration
Enumeration SHALL keep a path `v0 … vL` with edges `e1 … eL` only if it passes its semantic. Walk keeps every path. Trail SHALL reject a path in which a relationship ID repeats. Acyclic SHALL reject a path in which any two of `v0 … vL` are equal, end nodes included, as GQL `ACYCLIC` defines it; a length-0 path is acyclic and a path through a self-loop is not. This is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), which compares only `v0 … v(L-2)`.

#### Scenario: Trail counts as native and acyclic counts
- **WHEN** paths from one node are enumerated on native's test graphs: the two-cycle with trail 1..3, the three-cycle with acyclic 3..3 and 1..3, and the complete four-node `knows` graph with trail 3..3 and acyclic 3..3 and 4..4
- **THEN** the trail counts are 2 and 24, as native's own tests expect, and the acyclic counts are 0 and 2 on the three-cycle and 6 and 0 on the complete graph, where native's tests expect 1 for the three-cycle 3..3 and 54 for the complete graph 4..4

#### Scenario: Acyclic against a reference
- **WHEN** acyclic paths are enumerated on seeded multigraphs with cycles, self-loops and parallel edges, forward, backward and in both directions, with bounds 0..U and 1..U for U from 1 to 4, and with one and four workers
- **THEN** the reported paths equal those of a plain-Java reference that enumerates every walk and keeps those whose nodes are pairwise distinct

#### Scenario: Self-loop is not acyclic
- **WHEN** acyclic paths of length 1..4 are enumerated from node 0 of the graph `0 → 1`, `1 → 1`, `1 → 2` with 1, 2 and 8 workers
- **THEN** only the length-1 path to node 1 and the length-2 path to node 2 are reported, in every run

### Requirement: Weighted shortest search
The weighted shortest search SHALL find, from one source at a time, the lowest total weight over every path of at most its maximum level's hops to each destination, and with all paths every path of that cost that visits no node twice, otherwise one. It SHALL relax level by level, collecting a level's candidate arrivals before it keeps, per node, the lowest one when it is lower than every cost the node reached in fewer hops, or equal under all paths. Every kept state SHALL record its parent edges, and a path SHALL be rebuilt along them. Its buffers SHALL be leased from the governor and grown geometrically.

#### Scenario: Exact under the hop bound
- **WHEN** a destination's cheapest path has more hops than the maximum level and a costlier path fits
- **THEN** the search returns the costlier path's cost, the lowest within the bound
