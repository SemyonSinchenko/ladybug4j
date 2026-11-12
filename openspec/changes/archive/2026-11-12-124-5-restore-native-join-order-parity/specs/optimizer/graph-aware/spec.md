# Spec Delta

## ADDED Requirements

### Requirement: Native join order on recorded workload shapes
For each shape in the optimizer fixture manifest's `database.shapePlans`, the optimizer SHALL choose native's join order and build sides under the fixture's statistics, or an equal-cost plan when native's is enumerated at that cost. A shape whose native enumeration truncates at `MAX_NUM_SUBGRAPH` is exempt, since the survivors follow native's hash-container order; it is checked for a stated property.

#### Scenario: Interest hop joined, not chained
- **WHEN** the LSQB q6 shape (`person1-knows->person2-knows->person3-hasInterest->tag`, `person1 <> person3`) is optimized with the fixture's statistics
- **THEN** the chosen plan equals native's recorded plan: both `knows` hops extend from one scan of `person2`, and `hasInterest` joins through a hash join instead of extending once per two-hop path

#### Scenario: Endpoint property without a pattern build
- **WHEN** the `b02` fan-in shape that projects a property of the middle node is optimized with the fixture's statistics
- **THEN** the chosen plan equals native's recorded plan: it starts from a scan of the middle node with that property, extends both relationships from it, and does not build the whole pattern keyed by the middle node's ID

#### Scenario: Triangle with location keeps two-hop paths out of hash tables
- **WHEN** the LSQB q3 shape (three persons in a `knows` triangle, each located in a city of one country) is optimized with the fixture's statistics
- **THEN** no hash-join build side holds a pattern made only of `knows` relationships with two or more hops

### Requirement: Native join-order transitions
Cost-based join-order enumeration SHALL offer only transitions native `v0.22.1` `plan_join_order.cpp` offers: extensions as `isNodeSequentialOnPlan` allows, hash joins below the subgraph's maximum retained cost, and no seeded reference plan. Until the processor executes an intersection (change 147), it SHALL offer no worst-case optimal intersection, so cycles close through hash joins.

#### Scenario: Unfiltered chains are not continued
- **WHEN** a query graph is enumerated with a cost model and a plan scans `a`, then extends to `b` with no filter below the outermost extension
- **THEN** no plan extends further from `b` on top of it

#### Scenario: Hash-join candidates are gated by the subgraph's maximum cost
- **WHEN** a hash-join candidate is offered for a subgraph during cost-based enumeration
- **THEN** it is added only when native `computeHashJoinCost` over its unflattened inputs, with the output estimated on them, is below the subgraph's maximum retained cost, read once before the subgraph's candidates; a candidate for a subgraph without plans is compared with the largest cost

#### Scenario: Cycles close through hash joins until intersections execute
- **WHEN** benchmark query 30 is enumerated with a cost model
- **THEN** no plan contains an intersection, its cycle closes through a hash join, and statistics-free enumeration still offers the intersection closure
