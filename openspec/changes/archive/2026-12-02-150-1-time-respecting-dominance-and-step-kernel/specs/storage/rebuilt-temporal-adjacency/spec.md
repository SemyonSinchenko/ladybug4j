# Spec Delta

## ADDED Requirements

### Requirement: Relationship scans with a range per bound node
A relationship scan over a temporal adjacency SHALL accept, for each bound node of a batch, its own lower and upper bound with their inclusiveness, and SHALL return for each bound node exactly its committed edges inside its own range, once each, in ascending native order, with every requested property column read at those edges.

#### Scenario: Different ranges in one batch
- **WHEN** one batch scans three bound nodes with three different ranges, one of them empty, over nodes with parallel edges of equal values and null values
- **THEN** each node's edges equal a full scan filtered by that node's range, nulls excluded, in native order, and the empty range returns no edge

#### Scenario: Requested columns at ranged edges
- **WHEN** a ranged scan requests the range property and one other relationship property
- **THEN** both columns hold, for every returned edge, the values a full scan returns for that edge

#### Scenario: Pinned for the whole search
- **WHEN** derived memory is requested while a time-respecting search reads ranged scans of a temporal adjacency
- **THEN** the adjacency is not evicted before the search closes, and a search that finds it unavailable at its start reads every edge, returns the same rows, and its profile reports `SCAN` with the reason
