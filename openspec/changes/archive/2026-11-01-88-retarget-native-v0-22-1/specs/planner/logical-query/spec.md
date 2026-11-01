# Spec Delta

## MODIFIED Requirements

### Requirement: Native-shaped logical operators
Logical operators SHALL use native `v0.22.1` `LogicalOperatorType` names and codes. Each operator SHALL expose its children in native order, its output schema, and a stable operator ID. The plan root's output expressions SHALL match the bound statement's result columns in order.

#### Scenario: Operator type codes
- **WHEN** the logical operator type list is compared with the tag's `LogicalOperatorType` enumeration
- **THEN** every name and ordinal code matches, including `GROUPED_REACHABLE_COUNT` after `FLATTEN` and the shifted codes of every later type

#### Scenario: Result columns
- **WHEN** benchmark query 1 is planned
- **THEN** the root's output expressions are `p.firstName` and `p.lastName` in that order, with the bound result's column names

### Requirement: Reference interpreter key ordering
The logical plan interpreter SHALL order an order-by's rows with the key ordering and null placement of the `processor/order-by` capability: nulls after every value for an ascending key and before every value for a descending key, as native `v0.22.1` does. Tied rows SHALL keep their input order.

#### Scenario: Interpreter null placement
- **WHEN** the interpreter runs an order-by over rows with null and non-null keys, once ascending and once descending
- **THEN** the null rows come last in the ascending result and first in the descending result

#### Scenario: Interpreter ties are stable
- **WHEN** the interpreter runs an order-by over rows with equal keys
- **THEN** the tied rows keep their input order

### Requirement: Join-order alternatives
The planner SHALL enumerate legal plans for each query graph. Each plan uses a start scan, extensions, multi-key hash joins, intersections, and primary-key lookup joins, within the native enumeration limits. Every enumerated plan SHALL satisfy the same schema and coverage rules as the reference plan. Truncation at a limit SHALL be reported, never silent. Intersection candidates SHALL treat a node as connected when it is an endpoint of a selected relationship, as `v0.22.1` does.

#### Scenario: Alternatives include the reference plan
- **WHEN** the alternatives of each benchmark query graph are enumerated
- **THEN** the reference plan's join order is among them, and every alternative passes the plan validator

#### Scenario: Different start nodes
- **WHEN** the alternatives of benchmark query 2 are enumerated
- **THEN** plans starting from a scan of `p` and from a scan of `post` are both present

#### Scenario: Cycle alternatives
- **WHEN** the alternatives of benchmark query 30 are enumerated
- **THEN** both a multi-key hash-join closure and an intersection closure are present

#### Scenario: Lookup-join alternative
- **WHEN** a query graph meets the lookup-join conditions of the `optimizer/graph-aware` capability
- **THEN** its alternatives include a primary-key lookup over the outer plan that binds the join node's remaining properties, encoded as native `LKP(...)`, and it passes the plan validator

### Requirement: Hash-join and intersection SIP information
Hash joins and intersections SHALL carry native `SIPInfo`: a `SemiMaskPosition` (`NONE`, `ON_BUILD`, `ON_PROBE`, `PROHIBIT_PROBE_TO_BUILD`, `PROHIBIT`), an `SIPDependency`, and an `SIPDirection`, with native names and codes. Validation SHALL require that every position other than `NONE` or a prohibition matches a semi masker on the side native places it, keyed on a join node ID. Flattens that factorization appends between the join and that side's maskers or accumulate are allowed. An intersection marked `PROHIBIT_PROBE_TO_BUILD` MAY carry build-to-probe semi maskers on its probe side, as `v0.22.1` places them.

#### Scenario: Native codes
- **WHEN** the SIP enumerations are compared with the tag's `side_way_info_passing.h`
- **THEN** every name and code matches

#### Scenario: Build-to-probe SIP
- **WHEN** a test sets `ON_BUILD`, `BUILD_DEPENDS_ON_PROBE`, `BUILD_TO_PROBE` on a hash join and places a semi masker on the build root keyed on the join node ID
- **THEN** the plan passes the before-physical-mapping checkpoint and explain prints the SIP information on the join

#### Scenario: SIP without its masker
- **WHEN** a hash join has position `ON_BUILD` but no semi masker on its build side
- **THEN** every checkpoint rejects the plan

#### Scenario: Intersection with probe-side masks
- **WHEN** a test builds an intersection marked `PROHIBIT_PROBE_TO_BUILD` whose probe-side node scans are masked by semi maskers on its builds
- **THEN** the plan passes every checkpoint
