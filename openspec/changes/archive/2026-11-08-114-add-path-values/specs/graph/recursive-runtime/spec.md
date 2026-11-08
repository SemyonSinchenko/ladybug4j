# Spec Delta

## MODIFIED Requirements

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

## ADDED Requirements

### Requirement: Path element order and semantics
Path elements SHALL be reported for the same paths, in the same order, as enumeration without elements, under walk, trail and acyclic semantics and with path-node and output-node masks. Element list capacity SHALL grow under the memory governor with checked size arithmetic, and SHALL be reused across batches and runs.

#### Scenario: Elements follow the semantic
- **WHEN** trail and acyclic paths of length 1..4 are enumerated with and without path elements on a seeded graph with cycles
- **THEN** both runs report the same destinations and lengths in the same order, and every reported element list passes the trail rule or the acyclic rule (no two of `v0 … v(L-2)` equal)
