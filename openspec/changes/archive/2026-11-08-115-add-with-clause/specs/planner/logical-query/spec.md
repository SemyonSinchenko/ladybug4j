# Spec Delta

## ADDED Requirements

### Requirement: WITH boundaries add no operator of their own
A `WITH` part SHALL be planned with the projection-body operators of a `RETURN`, followed by a filter for its predicate, and nothing else: no accumulate, result collector, or flatten beyond those the operators' native factorization rules require, as native `planQueryPart` does at `v0.22.1`.

#### Scenario: Plain carried projection
- **WHEN** `MATCH (a:Person) WITH a RETURN a.ID` is planned
- **THEN** the plan is the node scan, a projection of `a._ID` and `a.ID`, and the final projection, with no accumulate

#### Scenario: Aggregating WITH with predicate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is planned without optimization
- **THEN** the first part is a projection of the aggregate inputs and keys, an aggregate keyed on `a._ID` and the carried properties of `a`, a projection of the items, and a filter `c > 1` directly above it

#### Scenario: Ordered and limited WITH
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 3 MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is planned without optimization
- **THEN** the first part is a projection, an order-by on `a.ID`, a projection, a multiplicity reducer and a limit of 3, and the second part joins on top of it

#### Scenario: Distinct WITH
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b RETURN b.ID` is planned
- **THEN** the first part is a projection and a distinct keyed on `b._ID` and the carried properties of `b`

### Requirement: Correlated scan of a carried node
When a later part's query graph contains a node whose internal ID the previous plan projects, that node SHALL be planned by an ID-only scan whose cardinality is capped at the previous plan's cardinality, unless the node has a predicate over constants, as native `planBaseTableScans` does. A query graph whose nodes are all carried and that has no relationship SHALL add no join.

#### Scenario: Carried node rescanned by ID
- **WHEN** `MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN b.ID` is planned
- **THEN** the hash join's build side starts with an ID-only scan of `a` followed by the extension to `b`, the probe side ends with the first part's projection, and the join key is `a._ID`

#### Scenario: Re-matching only the carried node
- **WHEN** `MATCH (a:Person) WITH a MATCH (a) RETURN a.ID` is planned
- **THEN** the plan has no hash join and no cross product

### Requirement: Multi-part plan validation
Plan validation SHALL check every part of a multi-part plan: each operator consumes only expressions in its input scope, each part's projection-body predicate is applied exactly once above that part's projection body, and a later part reads a carried property only from the projection that carried it.

#### Scenario: Out-of-scope carried property
- **WHEN** a hand-built multi-part plan's second part reads a property that the first part's projection does not carry
- **THEN** validation fails with a `PlannerInvariantException`, never a user diagnostic
