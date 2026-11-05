## ADDED Requirements

### Requirement: Parent recording
A walk run MAY record parents. It SHALL then keep, for every entry of level `L + 1`, one parent record per passing edge that reached it from level `L`: the parent entry, the edge's relationship ID and the level. A node's records SHALL be listed by descending level. Records SHALL live in primitive buffers leased from `EXECUTION`, reused across runs and released when the runtime closes.

#### Scenario: Parents of a diamond
- **WHEN** a walk run with parent recording starts from node 0 of the graph `0 → 1`, `0 → 2`, `1 → 3`, `2 → 3`
- **THEN** node 3 has two level-2 records, with parents 1 and 2 and the IDs of their edges, and nodes 1 and 2 have one level-1 record each

#### Scenario: Parent buffers are reused
- **WHEN** the same parent-recording run is repeated 1000 times on one runtime instance
- **THEN** no native allocation happens after the first run, and every run enumerates the same paths

### Requirement: Path enumeration
After a parent-recording run, the runtime SHALL enumerate, for each reached destination, every walk from the source whose length lies within the bounds, by following parent records back to level 0. A lower bound of 0 SHALL add exactly one length-0 path from the source to itself. Each path SHALL be reported once, as its destination and length.

#### Scenario: Walk count
- **WHEN** paths of length 1..3 are enumerated from node 0 of the cycle `0 → 1 → 0`
- **THEN** exactly three paths are reported: to 1 with length 1, to 0 with length 2, and to 1 with length 3

#### Scenario: Zero lower bound
- **WHEN** paths of length 0..2 are enumerated from node 0 of the cycle `0 → 1 → 0`
- **THEN** exactly one length-0 path to node 0 is reported, besides the length-1 and length-2 paths

#### Scenario: Enumeration equals multiplicity
- **WHEN** a seeded multigraph is run once with walk multiplicity and once with parent recording, with the same bounds
- **THEN** for every destination and length, the number of enumerated paths equals the level's multiplicity

### Requirement: Path semantics at enumeration
Enumeration SHALL keep a path `v0 … vL` with edges `e1 … eL` only if it passes its semantic. Walk keeps every path. Trail SHALL reject a path in which a relationship ID repeats. Acyclic SHALL reject a path in which two of `v0 … v(L-2)` are equal, which is the rule native `v0.22.1` applies: the last two nodes are never compared.

#### Scenario: Native trail and acyclic counts
- **WHEN** paths from one node are enumerated on native's test graphs: the two-cycle with trail 1..3, the three-cycle with acyclic 3..3, and the complete four-node `knows` graph with trail 3..3 and acyclic 4..4
- **THEN** the counts are 2, 1, 24 and 54, as native's own tests expect

#### Scenario: Acyclic against a reference
- **WHEN** acyclic paths of length 1..5 are enumerated on a seeded graph with cycles and no self-loops
- **THEN** the reported paths equal those of a plain-Java reference that enumerates every walk and applies the acyclic rule

### Requirement: Path node and output masks
Enumeration MAY take a path-node mask and an output-node mask. A path SHALL be kept only if every intermediate node `v1 … v(L-1)` is in the path-node mask; the source and the destination are never tested against it. A destination outside the output-node mask SHALL report no path.

#### Scenario: Intermediate nodes only
- **WHEN** paths of length 1..2 are enumerated on `0 → 1 → 2` with a path-node mask that holds only nodes 0 and 2
- **THEN** the length-1 path to node 1 is reported and the length-2 path through node 1 is not

#### Scenario: Output mask
- **WHEN** the same run has an output-node mask that holds only node 2
- **THEN** only paths ending at node 2 are reported

### Requirement: Enumeration in batches
Enumeration SHALL fill caller-owned batches of destination IDs and lengths and resume where the previous batch ended. It SHALL allocate no Java object per path or per parent record, use primitive stacks bounded by the upper bound, observe stop requests once per batch, and stop after a caller-given number of paths.

#### Scenario: Resumed enumeration
- **WHEN** 10 000 paths are enumerated into batches of 2048
- **THEN** five batches report them, the concatenation equals a single unbounded enumeration, and allocated bytes after warm-up stay within the per-job constant

#### Scenario: Path limit
- **WHEN** enumeration is asked to stop after 5 paths
- **THEN** exactly 5 paths are reported and the enumeration reports that it ended at the limit
