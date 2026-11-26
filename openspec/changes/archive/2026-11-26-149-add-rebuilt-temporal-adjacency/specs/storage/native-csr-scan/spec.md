# Spec Delta

## ADDED Requirements

### Requirement: Range-bounded expansion
An extend that reads through a temporal adjacency SHALL return, for every bound node, exactly the rows the plain extend returns with the same owned predicates: the same edges with native multiplicities, committed visibility, semi-mask and deleted-edge handling, the same relationship IDs and property values, in native adjacency order.

#### Scenario: Same rows in the same order
- **WHEN** a one-worker extend with an owned window runs once through the temporal adjacency and once over every edge, over edges with ties, nulls, deleted edges and parallel edges in both directions
- **THEN** both return identical rows in identical order

### Requirement: Range-bounded decode
For a bound node it narrows, an extend that reads through a temporal adjacency SHALL decode neighbour IDs and properties only for edges inside the range. A node whose list is short, or keeps a large share of its edges in range, MAY be read whole and filtered by the owned predicates.

#### Scenario: Only in-range edges decoded
- **WHEN** a window keeps 1 % of the edges of a bound node with thousands of edges
- **THEN** the extend decodes property values for those edges only, and its profile reports the edges skipped through the temporal adjacency
