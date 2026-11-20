## MODIFIED Requirements

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans for each query graph from start scans, extensions, multi-key hash joins, intersections, and primary-key lookup joins, within the native limits. By default it SHALL extend only as `isNodeSequentialOnPlan` allows; a transition beyond native's SHALL follow "Native join-order transitions" of the `optimizer/graph-aware` capability, which keeps the recorded native workload plans as its regression guards. Every plan SHALL satisfy the reference plan's schema and coverage rules. Only statistics-free enumeration seeds the reference plan. Truncation SHALL be reported. Intersection candidates SHALL count a selected relationship's endpoints as connected, as native does.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each benchmark query graph are enumerated without statistics
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Unfiltered extension chains are not continued
- **WHEN** a two-hop path `(a)-[]->(b)-[]->(c)` without predicates is enumerated with a cost model and the default transitions
- **THEN** no complete plan scans `a` and extends to `b` and then to `c`; the second relationship joins through a hash join or a plan that scans `b`

#### Scenario: A filter inside the chain allows continuing it
- **WHEN** a plan scans `a`, extends to `b`, and filters, and then extends to `c`
- **THEN** the enumerator may extend from `b` and from `c` on top of it; a filter on the scan of `a` allows it as well, and a filter above the outermost extension does not

#### Scenario: Different start nodes
- **WHEN** the alternatives of benchmark query 2 are enumerated
- **THEN** plans starting from a scan of `p` and from a scan of `post` are both present

#### Scenario: Cycle alternatives
- **WHEN** the alternatives of benchmark query 30 are enumerated
- **THEN** both a multi-key hash-join closure and an intersection closure are present

#### Scenario: Lookup-join alternative
- **WHEN** a query graph meets the lookup-join conditions of the `optimizer/graph-aware` capability
- **THEN** its alternatives include a primary-key lookup over the outer plan that binds the join node's remaining properties, encoded as native `LKP(...)`, and it passes the plan validator

### Requirement: Recursive extend plan shape
By default, a recursive relationship SHALL be planned as native `appendRecursiveExtend` plans it, without a path-property probe: an inner hash join on the bound node's internal ID whose probe side is a recursive extend and whose build side is the plan that binds the bound node. In this shape the recursive extend SHALL have no child except an optional node-predicate semi-mask plan. A change MAY plan another shape, such as a recursive extend driven directly by the plan that binds the bound node, when its design justifies the shape with the reason and a measurement. Any other shape SHALL produce the same rows with the same multiplicities as the default shape for every query, including empty sources, null-extended optional legs, limits pushed into the recursive extend, and node and relationship predicates, and SHALL keep "Recursive extend carries its bound pattern".

#### Scenario: Recursive plan
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is planned with the default shape
- **THEN** the plan holds a hash join keyed on `a._ID` whose probe side is a `RECURSIVE_EXTEND` from `a` to `b` and whose build side scans and filters `a`

#### Scenario: Node predicate plan
- **WHEN** a recursive comprehension with a node predicate is planned with the default shape
- **THEN** the recursive extend's only child is a scan of the recursive node's tables, a filter on the node predicate, and a semi masker with target type `RECURSIVE_EXTEND_PATH_NODE`

#### Scenario: Another shape keeps rows and multiplicities
- **WHEN** a change plans recursive relationships in a shape other than the default and runs the recursive planner and runtime test queries, including duplicate source rows, sources without paths, and a limit
- **THEN** every query returns the same rows with the same multiplicities as with the default shape, and the change's design records why the shape was chosen

### Requirement: Recursive relationships in join enumeration
By default, the join-order enumerator SHALL place a recursive relationship only through relationship scans and index-nested-loop extensions, as native does; a shape allowed under "Recursive extend plan shape" MAY place it otherwise, under that requirement's rule on rows and multiplicities. A recursive relationship MUST NOT become an intersection, a packed extension, a primary-key lookup join, or a direct relationship count.

#### Scenario: Recursive relationship in a longer pattern
- **WHEN** `MATCH (x:Person)-[:knows]->(a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is planned with the default recursive shape
- **THEN** every candidate plan places the recursive relationship as a recursive extend under a hash join, and none uses it in an intersection or packed extension
