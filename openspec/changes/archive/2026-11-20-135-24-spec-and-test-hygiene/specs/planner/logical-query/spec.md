## MODIFIED Requirements

### Requirement: Path tracking plans
When a query uses a recursive relationship's value, directly or through a named path or path function, the planner SHALL plan its recursive extend with path tracking and a `PATH_PROPERTY_PROBE` above it, as native `appendRecursiveExtend` with `TRACK_PATH`. The probe SHALL output the recursive relationship's RECURSIVE_REL value; the extend SHALL also output the path length.

#### Scenario: Tracked path plan
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p` is planned
- **THEN** EXPLAIN shows a `PATH_PROPERTY_PROBE` directly above a path-tracking `RECURSIVE_EXTEND`, and the plan serialization records the probe's output and its build children

#### Scenario: Length only
- **WHEN** `MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN length(p)` is planned
- **THEN** the plan has no path-property probe, and its recursive extend does not track paths
