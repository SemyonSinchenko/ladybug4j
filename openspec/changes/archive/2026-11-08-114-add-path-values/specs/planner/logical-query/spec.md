# Spec Delta

## MODIFIED Requirements

### Requirement: Recorded planner divergences
Where native relies on hash-container order, the planner SHALL use conjunct order, ascending group positions, and first-use order. Every flat transition SHALL be an explicit `Flatten` operator. Nodes without collected properties MUST NOT be joined. Undirected extensions MUST NOT materialize `_DIRECTION`. A recursive extend MUST NOT have a `PATH_PROPERTY_PROBE` above it while no path value is materialized, because native's projection push-down switches the probe to path tracking off and maps it to nothing in exactly that case.

#### Scenario: No empty node join
- **WHEN** a pattern node has no collected properties
- **THEN** the reference plan contains no scan or join for it beyond its binding extension

#### Scenario: No path-property probe
- **WHEN** a variable-length pattern whose path and recursive relationship variables are used only through `length`, or not at all, is planned
- **THEN** the plan contains no `PATH_PROPERTY_PROBE`, and its results equal the reference interpreter's

## ADDED Requirements

### Requirement: Path tracking plans
When a query uses a recursive relationship's value, directly or through a named path or path function, the planner SHALL plan its recursive extend with path tracking and a `PATH_PROPERTY_PROBE` above it, as native `appendRecursiveExtend` with `TRACK_PATH`. The probe SHALL output the recursive relationship's RECURSIVE_REL value; the extend SHALL also output the path length.

#### Scenario: Tracked path plan
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p` is planned
- **THEN** EXPLAIN shows a `PATH_PROPERTY_PROBE` directly above a path-tracking `RECURSIVE_EXTEND`, and the plan serialization records the probe's output and its build children

#### Scenario: Length only
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p)` is planned
- **THEN** the plan is unchanged from the plan before this change

### Requirement: Path-property probe build sides
A `PATH_PROPERTY_PROBE` SHALL have a node build side, a scan of the intermediate node tables keyed by node `_ID` with the node value's properties, only when the node value has a property field, and a relationship build side, a scan and extension keyed by relationship `_ID` with the relationship value's properties, only when the relationship value has a field beyond its base fields, as native maps them.

#### Scenario: Property-less elements
- **WHEN** a path is planned whose comprehension projection lists are `| {}, {}`
- **THEN** its probe has no build side and the path elements carry only their base fields

#### Scenario: Both build sides
- **WHEN** `MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e` is planned over a `KNOWS` with properties
- **THEN** the probe has a node build side over `P` and a relationship build side over `KNOWS`, each projecting exactly the value's properties
