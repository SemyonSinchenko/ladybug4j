## MODIFIED Requirements

### Requirement: Native pass order
The optimizer's default pass sequence SHALL be the native `v0.22.1` `Optimizer::optimize` passes in native order. Each pass is implemented, partial, or a placeholder. Optimizer-specific steps SHALL sit at fixed, documented positions in this sequence. A change MAY reorder, repeat, or insert passes, or move an optimizer-specific step, when its design records why, with a measurement of the plans the departure changes; the resulting sequence SHALL be fixed and deterministic, and the optimizer fixture manifest SHALL record each departure from native order with the change that made it. These semantic ordering constraints SHALL hold in every sequence: every flatten is stripped before the rewrites and factorization is reconstructed after every pass that adds, removes or replaces an operator (the aggregate-key-dependency pass and the unnecessary-distinct removal included), so no flatten is placed for a removed operator; the validation checkpoints keep their positions under "Validation checkpoints"; and every sequence preserves results under "Optimization preserves results".

#### Scenario: Pass list matches native
- **WHEN** the optimizer's pass list is compared with the native pass order recorded in the optimizer fixture manifest
- **THEN** every native pass appears once, in native order, with its native name and its status, except where the manifest records a departure with the change that made it

#### Scenario: Factorization follows distinct removal
- **WHEN** the pass list is read
- **THEN** the factorization rewrite runs after the aggregate-key-dependency pass and the unnecessary-distinct removal, so no flatten is placed for a removed distinct, and in the default sequence it runs before the unnecessary-order-by removal, as in `v0.22.1`

#### Scenario: Departing sequence keeps results
- **WHEN** a test optimizes the 30 benchmark queries with a sequence that repeats a pass or moves one to a later position, keeping the semantic ordering constraints
- **THEN** every optimized plan passes the checkpoints, returns the reference result, and has the same explain text and trace on every run

### Requirement: Native cardinality estimation
Cardinality estimates SHALL by default follow the native `v0.22.1` estimator: node-domain scans, primary-key scans of one row, equality selectivity `1/NDV` or `0.01`, ordered comparisons of a single-label property with a folded literal from the column's persisted range, other predicates `0.1`, extension rates from relationship degree statistics, node-ID hash-join and intersection formulas, flattening by group multiplier, and aggregate key domains. A change MAY replace a formula or a constant, or add an input such as relationship property statistics, when its design records why, with a measurement of the plans the replacement changes; the optimizer fixture manifest SHALL then mark each affected case as a departure from native with that change and its expected estimate. Every estimate SHALL be deterministic for equal statistics and plans. Estimates saturate instead of overflowing.

#### Scenario: Native estimates agree
- **WHEN** the optimizer estimates the queries listed in the optimizer fixture manifest against the fixture database
- **THEN** each estimate equals the native estimate recorded for the same query and operator, or, for a case the manifest marks as a departure, the expected estimate recorded with it

#### Scenario: Range selectivity from column statistics
- **WHEN** a filter `p.x > c`, `p.x >= c`, `p.x < c`, or `p.x <= c`, or its mirrored form `c < p.x`, compares a single-label property with a folded literal, possibly through binder-inserted casts, and the column has a persisted range `[min, max]` with `min < max`
- **THEN** the selectivity is the fraction of `[min, max]` on the satisfying side of `c` (`(max - c) / (max - min)` for greater-than forms, `(c - min) / (max - min)` for less-than forms), clamped to `[0, 1]`, the estimate is the child cardinality times the selectivity truncated to an integer, and it is at least one row

#### Scenario: Single-valued column decides the predicate
- **WHEN** the same filter meets a column whose persisted minimum equals its maximum
- **THEN** the selectivity is 1 if that value satisfies the comparison and 0 otherwise, and the estimate is at least one row

#### Scenario: No range keeps the fixed selectivity
- **WHEN** the ordered comparison uses a parameter or a non-literal operand, or the column has no persisted range
- **THEN** the selectivity is `0.1`, as before the retarget

#### Scenario: Saturation
- **WHEN** an estimate's product exceeds the largest non-negative 64-bit value
- **THEN** the estimate is the largest value and no exception or negative value occurs

#### Scenario: Quotient of an overflowing product
- **WHEN** a hash-join or intersection product exceeds the largest 64-bit value but its quotient by the key domains does not
- **THEN** the estimate is the exact quotient, not the saturated product divided by the domains

### Requirement: Native cost model
Plan cost SHALL by default follow the native `v0.22.1` cost model: scans cost nothing, an extension adds input and output cardinality, a hash join adds probe cardinality, output cardinality, and the build penalty times the build's flat key cardinality, an intersection adds probe cardinality and build costs, a cross product adds both cardinalities, and a primary-key lookup join adds its number of probes to the outer plan's cost. A change MAY replace a formula or a constant when its design records why, with a measurement of the plans the replacement changes, and the recorded native workload plans stay its regression guards under "Native join order on recorded workload shapes". Costs are non-negative, deterministic for equal inputs, and saturate.

#### Scenario: Cost formulas
- **WHEN** a test computes the cost of hand-built scan, extend, hash-join, intersect, cross-product, and primary-key lookup-join plans with fixed statistics
- **THEN** each cost equals the native formula evaluated by hand with the cited constants, or, for an operator whose formula a change replaced, the formula that change's design records

#### Scenario: Cost saturation
- **WHEN** a cost's sum or product exceeds the largest non-negative 64-bit value
- **THEN** the cost is the largest value and no exception or negative value occurs

### Requirement: Cost-based join order
For each query graph, the optimizer SHALL enumerate join orders with cost-aware retention and SHALL choose the cheapest complete plan. Ties SHALL keep the first plan in enumeration order. It SHALL assemble the statement from the chosen plans through public plan assembly. Truncated enumeration SHALL be reported in the trace. A single-node join SHALL also offer the native `v0.22.1` primary-key lookup-join candidate.

#### Scenario: Statistics change the start node
- **WHEN** benchmark query 2 is optimized once with statistics where `Person` is much smaller than `Post` and once with the reverse
- **THEN** the chosen plans start from different node scans, and both return the reference result

#### Scenario: Stable tie-breaking
- **WHEN** two complete plans of a query graph have equal cost
- **THEN** the optimizer chooses the plan enumerated first, on every run

#### Scenario: Lookup join replaces a hash join for a small outer side
- **WHEN** a query joins an outer side of at most 1024 flat rows, built only from the operators native trusts and with at most two extends that have degree statistics, to a bare single-table scan of a node whose primary-key index exists and whose properties are not yet fetched, and the probes times the extends' maximum-to-average degree ratio is below the inner cardinality
- **THEN** the optimizer offers a primary-key lookup join costing the outer cost plus the number of probes, it competes with the hash-join candidates under the same retention, and the chosen plan costs no more than the native plan recorded in the optimizer fixture manifest under the native cost formulas, and with the default transitions and cost model it costs the same; when the two differ only by how an exact cost tie was broken, native's plan is among the enumerated plans at that cost

#### Scenario: Lookup join is not offered outside its conditions
- **WHEN** the outer side exceeds 1024 flat rows, contains an operator native does not trust such as an aggregate or an intersection, has more than two extends, or the inner side is not a bare single-table node scan with properties to fetch
- **THEN** no lookup-join candidate is offered and the plan choice is the same as without the candidate

### Requirement: Filters stay above a WITH projection
By default, filter pushdown MUST NOT move a filter from above a projection to below it; a projection starts a new pushdown, as native `FilterPushDownOptimizer` does. A pass MAY move a conjunct from above a projection to below it by substituting, for each alias the conjunct reads, the projected expression it names, when every substituted expression is deterministic: its functions are deterministic, have no side effects and call no random function. A moved conjunct MUST NOT pass a skip, a limit, an order-by with a limit, a distinct, or an aggregate, whether or not they belong to the same `WITH`; a `WITH … WHERE` conjunct reaches operators below an aggregate only through the group-key predicate pushdown. A moved conjunct that may raise an error SHALL follow the requirement "Only error-free conjuncts move". Moving a conjunct SHALL preserve results under "Optimization preserves results", and the trace SHALL record each moved conjunct.

#### Scenario: Predicate over a plain carried value
- **WHEN** `MATCH (a:Person) WITH a.ID AS id WHERE id = 1 RETURN id` is optimized with the default passes
- **THEN** the filter `id = 1` stays directly above the first part's projection, and the scan of `a` carries no pushed predicate from it

#### Scenario: Substitution through a deterministic projection
- **WHEN** the same query is optimized with a pass that substitutes projected expressions
- **THEN** the conjunct `a.ID = 1` may apply below the projection, the trace records the move, and the result equals the default plan's

#### Scenario: Non-deterministic projected expression
- **WHEN** a `WITH` projects an expression whose function is non-deterministic or calls a random function, and its `WHERE` reads that alias
- **THEN** the conjunct stays above the projection

#### Scenario: Operators that keep rows by position or group
- **WHEN** `MATCH (a:Person) WITH a.ID AS id ORDER BY id LIMIT 3 WHERE id > 1 RETURN id` and `MATCH (a:Person) WITH DISTINCT a.firstName AS name WHERE name <> 'Jan' RETURN name` are optimized with a pass that substitutes projected expressions
- **THEN** the first filter stays above the limit, so the result holds those of the first three IDs that exceed 1, and the second filter stays above the distinct, and both results equal the default plans'

#### Scenario: Fallible conjunct stays behind native's earlier filter
- **WHEN** `MATCH (a:Person) WHERE a.ID <> 0 WITH a.ID AS id WHERE 100 / id > 1 RETURN id` is optimized with a pass that substitutes projected expressions, over a table that holds a person with `ID` 0
- **THEN** a moved `100 / a.ID > 1` is applied only to rows that passed `a.ID <> 0`, no division-by-zero error is raised, and the result equals the default plan's

### Requirement: Native join order on recorded workload shapes
For each shape in the optimizer fixture manifest's `database.shapePlans`, the recorded native plan SHALL be a regression guard: under the fixture's statistics, the optimizer's chosen plan SHALL cost no more than native's recorded plan under the native cost formulas, and SHALL be no slower than native's plan in measured time. With the default enumeration and cost model, the optimizer SHALL choose native's join order and build sides, or an equal-cost plan when native's is enumerated at that cost. A change that makes the optimizer choose another plan for a recorded shape SHALL record in its design the measured time of the chosen plan and of native's plan on that shape. A shape whose native enumeration truncates at `MAX_NUM_SUBGRAPH` is exempt from the cost comparison, since the survivors follow native's hash-container order; it is checked for a stated property.

#### Scenario: Interest hop joined, not chained
- **WHEN** the LSQB q6 shape (`person1-knows->person2-knows->person3-hasInterest->tag`, `person1 <> person3`) is optimized with the fixture's statistics and the default enumeration and cost model
- **THEN** the chosen plan equals native's recorded plan: both `knows` hops extend from one scan of `person2`, and `hasInterest` joins through a hash join instead of extending once per two-hop path

#### Scenario: Endpoint property without a pattern build
- **WHEN** the `b02` fan-in shape that projects a property of the middle node is optimized with the fixture's statistics and the default enumeration and cost model
- **THEN** the chosen plan equals native's recorded plan: it starts from a scan of the middle node with that property, extends both relationships from it, and does not build the whole pattern keyed by the middle node's ID

#### Scenario: Triangle with location keeps two-hop paths out of hash tables
- **WHEN** the LSQB q3 shape (three persons in a `knows` triangle, each located in a city of one country) is optimized with the fixture's statistics
- **THEN** no hash-join build side holds a pattern made only of `knows` relationships with two or more hops

#### Scenario: A departing plan is no worse than native's
- **WHEN** a change's enumeration or cost model makes the optimizer choose a plan other than native's for a recorded shape
- **THEN** the chosen plan costs no more than native's recorded plan under the native cost formulas, returns the same result, and the change's design records both plans' measured times, with the chosen plan no slower

### Requirement: Native join-order transitions
By default, cost-based join-order enumeration SHALL offer exactly the transitions native `v0.22.1` `plan_join_order.cpp` offers: extensions as `isNodeSequentialOnPlan` allows, hash joins below the subgraph's maximum retained cost, and no seeded reference plan. A change MAY offer further transitions, or relax a native gate, when its design records why, with measurements of the plans the transitions change; every recorded workload shape SHALL then still pass "Native join order on recorded workload shapes". Until the processor executes an intersection (change 141), enumeration SHALL offer no worst-case optimal intersection, so cycles close through hash joins.

#### Scenario: Unfiltered chains are not continued
- **WHEN** a query graph is enumerated with a cost model and the default transitions, and a plan scans `a`, then extends to `b` with no filter below the outermost extension
- **THEN** no plan extends further from `b` on top of it

#### Scenario: Hash-join candidates are gated by the subgraph's maximum cost
- **WHEN** a hash-join candidate is offered for a subgraph during cost-based enumeration with the default transitions
- **THEN** it is added only when native `computeHashJoinCost` over its unflattened inputs, with the output estimated on them, is below the subgraph's maximum retained cost, read once before the subgraph's candidates; a candidate for a subgraph without plans is compared with the largest cost

#### Scenario: Cycles close through hash joins until intersections execute
- **WHEN** benchmark query 30 is enumerated with a cost model
- **THEN** no plan contains an intersection, its cycle closes through a hash join, and statistics-free enumeration still offers the intersection closure

#### Scenario: An added transition is guarded
- **WHEN** a change offers a transition that native does not offer
- **THEN** its design records measurements of the plans the transition changes, and every recorded workload shape's chosen plan still costs no more than native's recorded plan and is no slower in measured time

### Requirement: Filter pushdown
The optimizer SHALL push each filter down through filters, cross products, and extensions to the lowest operator whose output scope evaluates it. Filters re-applied above one operator SHALL be applied one at a time: each next filter is, among the conjuncts that the requirement "Only error-free conjuncts move" lets apply next, the one with the lowest estimated output cardinality. Ties, and every choice when statistics are missing, SHALL keep native order: equalities first, then the others, each in top-down plan order, with the first applied lowest.

#### Scenario: Filter reaches its scan
- **WHEN** a plan applies a filter on `pl.name` above an extension
- **THEN** after pushdown the filter sits directly above the scan of `pl`

#### Scenario: Tied filters keep native order
- **WHEN** benchmark query 20's two non-equality filters on `c` are re-applied, with statistics or without them
- **THEN** `c.length > 1000`, the upper filter of the planner's chain, is applied first, below the `CONTAINS` filter, and results are unchanged

#### Scenario: Filter order by selectivity
- **WHEN** benchmark query 21's two filters on `p2` are re-applied with statistics where `lastName` has more distinct values than `firstName`
- **THEN** the `lastName` filter is applied first, and results are unchanged

## ADDED Requirements

### Requirement: Only error-free conjuncts move
Every chain of filters SHALL have a reference order: the order in which the plan, before optimization, applies its conjuncts, lowest first; for the conjuncts of one `WHERE` placed at one operator it is their bound order. A conjunct whose definition cannot fail, because every function it calls is declared error-free, MAY be reordered, pushed into scans and extends, fused into generated stages and pushed through deterministic projections without regard to the reference order. A conjunct that may raise an error SHALL raise only at rows where every conjunct that precedes it in the reference order and is evaluable in its operator's output scope holds (a backend MAY compute it elsewhere when a failure there is discarded); under that condition it MAY be pushed down, owned by a scan or an extend, and fused with those predecessors into one stage. Estimates, costs and tie-breaks SHALL order only the conjuncts this requirement leaves free. Native `v0.22.1` is not an oracle here: it answers `WHERE t.x <> 0 AND 10 / t.x > 1` only because it applies each `AND` conjunct as a separate filter, and fails `WHERE t.x = 0 OR 10 / t.x > 1` (upstream issue LadybugDB/ladybug#1660); both succeed under this requirement and short-circuit `OR` (design D2.3 of change 135.15).

#### Scenario: A guard written first applies first
- **WHEN** `MATCH (a:F) WHERE a.y <> 0 AND a.x / a.y = 2 RETURN a.x` is optimized with statistics or without them, over rows that include `a.y = 0`
- **THEN** the division applies after `a.y <> 0`, although it is an equality, and the query returns its rows without an error

#### Scenario: An error-free conjunct moves ahead of one that may raise
- **WHEN** `MATCH (a:F) WHERE a.x / a.y = 2 AND a.id = 7 RETURN a.x` is optimized with statistics that estimate `a.id = 7` to keep fewer rows
- **THEN** `a.id = 7` applies first, the division is evaluated only at the rows it keeps, and the rows returned equal those of the reference order

#### Scenario: Conjuncts that may raise keep their written order
- **WHEN** `MATCH (a:F) WHERE 10 / a.x > 1 AND 10 / a.y > 1 RETURN a.x` is optimized with statistics that estimate the second conjunct to keep fewer rows
- **THEN** `10 / a.x > 1` applies first and `10 / a.y > 1` is evaluated only at the rows it keeps
