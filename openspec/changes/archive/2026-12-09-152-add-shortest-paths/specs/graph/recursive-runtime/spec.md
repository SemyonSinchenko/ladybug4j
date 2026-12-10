## MODIFIED Requirements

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

## ADDED Requirements

### Requirement: Weighted shortest search
The weighted shortest search SHALL find, from one source at a time, the lowest total weight over every path of at most its maximum level's hops to each destination, and with all paths every path of that cost that visits no node twice, otherwise one. It SHALL relax level by level, collecting a level's candidate arrivals before it keeps, per node, the lowest one when it is lower than every cost the node reached in fewer hops, or equal under all paths. Every kept state SHALL record its parent edges, and a path SHALL be rebuilt along them. Its buffers SHALL be leased from the governor and grown geometrically.

#### Scenario: Exact under the hop bound
- **WHEN** a destination's cheapest path has more hops than the maximum level and a costlier path fits
- **THEN** the search returns the costlier path's cost, the lowest within the bound
