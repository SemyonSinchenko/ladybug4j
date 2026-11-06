# Spec Delta

## ADDED Requirements

### Requirement: Whole-value property collection
A node or relationship value used anywhere in a statement SHALL make its binding operator produce every child of the value: the node's internal ID and all its properties from the node scan, and the relationship's internal ID and all its properties from the extension. A node whose value is used SHALL not be planned as a trivial node. A property used both directly and inside a value SHALL be scanned once.

#### Scenario: Node value scan
- **WHEN** `MATCH (n:P) RETURN n` is planned
- **THEN** the node scan of `n` produces `_ID` and every property of `P`, and the final projection assembles `n` from them

#### Scenario: Relationship value extension
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r` is planned
- **THEN** the extension produces `b`'s internal ID, `r._ID` and every property of `KNOWS`, and no property of `a` or `b` is scanned for `r`

### Requirement: Graph value keys carry the value as payload
An aggregate or distinct whose keys include a node or relationship value SHALL key on the value's internal ID and carry the value as a payload of that key, the first value seen per group, in key order. Its output schema SHALL contain both the internal ID and the value. No other key SHALL become a payload.

#### Scenario: Distinct over a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b` is planned
- **THEN** the distinct has the single key `b._ID` and the payload `b`, and EXPLAIN shows both

#### Scenario: Grouping by a value
- **WHEN** `MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)` is planned
- **THEN** the aggregate keys are `b._ID` only, `b` is its payload, and `count(*)` is the only aggregate
