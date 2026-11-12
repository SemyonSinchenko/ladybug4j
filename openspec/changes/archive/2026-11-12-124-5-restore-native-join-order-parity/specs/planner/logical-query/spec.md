# Spec Delta

## MODIFIED Requirements

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans for each query graph from start scans, extensions, multi-key hash joins, intersections, and primary-key lookup joins, within the native limits, extending only as `isNodeSequentialOnPlan` allows. Every plan SHALL satisfy the reference plan's schema and coverage rules. Only statistics-free enumeration seeds the reference plan. Truncation SHALL be reported. Intersection candidates SHALL count a selected relationship's endpoints as connected, as native does.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each benchmark query graph are enumerated without statistics
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Unfiltered extension chains are not continued
- **WHEN** a two-hop path `(a)-[]->(b)-[]->(c)` without predicates is enumerated with a cost model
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
