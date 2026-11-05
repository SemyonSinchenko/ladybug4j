## ADDED Requirements

### Requirement: Recursive extend plan shape
A recursive relationship SHALL be planned as native `appendRecursiveExtend` plans it, without a path-property probe: an inner hash join on the bound node's internal ID whose probe side is a recursive extend and whose build side is the plan that binds the bound node. The recursive extend SHALL have no child except an optional node-predicate semi-mask plan.

#### Scenario: Recursive plan
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is planned
- **THEN** the plan holds a hash join keyed on `a._ID` whose probe side is a `RECURSIVE_EXTEND` from `a` to `b` and whose build side scans and filters `a`

#### Scenario: Node predicate plan
- **WHEN** a recursive comprehension has a node predicate
- **THEN** the recursive extend's only child is a scan of the recursive node's tables, a filter on the node predicate, and a semi masker with target type `RECURSIVE_EXTEND_PATH_NODE`

### Requirement: Recursive extend carries its bound pattern
A recursive extend SHALL carry its bound and neighbour nodes, the relationship tables, the extend direction, the bounds, the path semantic, the relationship predicate, whether it has a node predicate, an optional row limit, and its output columns: the bound node ID, the neighbour node ID and the INT64 length. `EXPLAIN` SHALL show all of them.

#### Scenario: Explain shows the pattern
- **WHEN** `EXPLAIN` runs for a trail pattern `-[:knows* TRAIL 2..3 (r, n | WHERE r.w > 1)]->`
- **THEN** the recursive extend's line names `knows`, the direction, the bounds 2..3, the trail semantic and the relationship predicate

### Requirement: Recursive relationships in join enumeration
The join-order enumerator SHALL place a recursive relationship only through relationship scans and index-nested-loop extensions, as native does. A recursive relationship MUST NOT become an intersection, a packed extension, a primary-key lookup join, or a direct relationship count.

#### Scenario: Recursive relationship in a longer pattern
- **WHEN** `MATCH (x:Person)-[:knows]->(a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is planned
- **THEN** every candidate plan places the recursive relationship as a recursive extend under a hash join, and none uses it in an intersection or packed extension

### Requirement: Recursive extension rate
The cardinality of a recursive extension SHALL follow native `getExtensionRate`: the one-hop rate times the upper bound (at least 1), capped at the relationship count, times the recursive pattern factor 100. The recursive probe plan's cost SHALL be the build-side cardinality times native `RECURSIVE_EXTEND_SOURCE_COST`, 1000.

#### Scenario: Estimate of a recursive extension
- **WHEN** a recursive pattern over `knows` with bounds 1..3 is estimated against the fixture database
- **THEN** its estimate equals the native formula computed from the fixture statistics

## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: optional match, shortest paths, subqueries, `UNWIND`, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose match clause is optional
- **THEN** planning fails with the unsupported-plan diagnostic naming optional match

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Semi masker operator
The plan SHALL support native `SemiMasker` with key type `NODE`, a target type, a node internal-ID key, and its node table IDs. Its schema SHALL equal its child's. Its targets SHALL be derived from structure: for `SCAN_NODE`, the scans of the key node in the opposite subtree of the owning join; for `EXTEND_NBR_NODE`, the extensions binding that node there; for `RECURSIVE_EXTEND_INPUT_NODE` and `RECURSIVE_EXTEND_OUTPUT_NODE`, the recursive extends there whose bound or neighbour node is the key node; for `RECURSIVE_EXTEND_PATH_NODE`, the recursive extend that owns the masker. Validation MUST reject a masker without a target.

#### Scenario: Targets are resolved
- **WHEN** a build-side semi masker keyed on `b._ID` targets `SCAN_NODE` and the probe side scans `b`
- **THEN** target resolution returns exactly that scan

#### Scenario: Recursive targets are resolved
- **WHEN** a build-side semi masker keyed on `a._ID` targets `RECURSIVE_EXTEND_INPUT_NODE` and the probe side is a recursive extend from `a`
- **THEN** target resolution returns exactly that recursive extend

#### Scenario: Unsupported key kinds
- **WHEN** a semi masker uses key type `PATH` or `NODE_ID_LIST`, or a GDS target type
- **THEN** validation fails through the unsupported-plan entry, naming the key or target kind

#### Scenario: Masker without target
- **WHEN** a semi masker's key node is not scanned or extended in the opposite subtree
- **THEN** every checkpoint rejects the plan

### Requirement: Recorded planner divergences
Where native relies on hash-container order, the planner SHALL use conjunct order, ascending group positions, and first-use order. Every flat transition SHALL be an explicit `Flatten` operator. Nodes without collected properties MUST NOT be joined. Undirected extensions MUST NOT materialize `_DIRECTION`. A recursive extend MUST NOT have a `PATH_PROPERTY_PROBE` above it while no path value is materialized, because native maps that probe to nothing in exactly that case.

#### Scenario: No empty node join
- **WHEN** a pattern node has no collected properties
- **THEN** the reference plan contains no scan or join for it beyond its binding extension

#### Scenario: No path-property probe
- **WHEN** any variable-length pattern of this change is planned
- **THEN** the plan contains no `PATH_PROPERTY_PROBE`, and its results equal the reference interpreter's
