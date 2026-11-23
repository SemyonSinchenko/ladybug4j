## MODIFIED Requirements

### Requirement: Path element order and semantics
Path elements SHALL be reported for the same paths, in the same order, as enumeration without elements, under walk, trail and acyclic semantics and with path-node and output-node masks. Element list capacity SHALL grow under the memory governor with checked size arithmetic, and SHALL be reused across batches and runs.

#### Scenario: Elements follow the semantic
- **WHEN** trail and acyclic paths of length 1..4 are enumerated with and without path elements on a seeded graph with cycles
- **THEN** both runs report the same destinations and lengths in the same order, and every reported element list passes the trail rule or the acyclic rule (no two of `v0 … vL` equal, the end nodes included)

## REMOVED Requirements

### Requirement: Path semantics at enumeration
**Reason**: It pinned native `v0.22.1`'s acyclic rule, which compares only `v0 … v(L-2)` and so keeps paths that revisit a node; acyclic paths now follow GQL `ACYCLIC`.
**Migration**: Replaced by "GQL path semantics at enumeration", which keeps the walk and trail rules.

## ADDED Requirements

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
