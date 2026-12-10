# graph-aware Specification

## Purpose

Turns a validated planner-output plan into an optimized logical plan. It chooses join order and access paths from native statistics with the native `v0.22.1` cost model, then runs the native rewrite passes in native order: pushdown, factorization, SIP, top-k, and specialized count and existence plans. Physical mapping receives a plan that already avoids work.

## Requirements

### Requirement: Optimizer entry point
The optimizer SHALL turn one bound statement and one statistics snapshot into one optimized logical plan, or throw. It MUST NOT mutate the bound statement, the statistics, or any input plan, and it MUST NOT access storage or allocate native memory. The returned plan SHALL have passed the before-physical-mapping checkpoint and SHALL carry estimates when statistics were usable.

#### Scenario: Benchmark queries optimize
- **WHEN** each of the 30 benchmark queries is optimized with statistics of the benchmark fixture database
- **THEN** each result passes the before-physical-mapping checkpoint and carries a cardinality and cost estimate for every operator

#### Scenario: Failure returns nothing
- **WHEN** a pass produces a plan that fails a checkpoint
- **THEN** optimization throws a planner invariant error naming the last pass that changed the plan and the checkpoint, keeping the original failure as its cause, and no partial plan is returned

### Requirement: Native pass order
The optimizer's default pass sequence SHALL be the native `v0.22.1` `Optimizer::optimize` passes in native order. A database configuration MAY add opt-in and user rules (`optimizer/rule-plugins`) before or after passes of this sequence; such a configured sequence is not a departure under this requirement, keeps every semantic ordering constraint below, and is disclosed in the trace. Each pass is implemented, partial, or a placeholder. Optimizer-specific steps SHALL sit at fixed, documented positions in this sequence. A change MAY reorder, repeat, or insert passes, or move an optimizer-specific step, when its design records why, with a measurement of the plans the departure changes; the resulting sequence SHALL be fixed and deterministic, and the optimizer fixture manifest SHALL record each departure from native order with the change that made it. These semantic ordering constraints SHALL hold in every sequence: every flatten is stripped before the rewrites and factorization is reconstructed after every pass that adds, removes or replaces an operator (the aggregate-key-dependency pass and the unnecessary-distinct removal included), so no flatten is placed for a removed operator; the validation checkpoints keep their positions under "Validation checkpoints"; and every sequence preserves results under "Optimization preserves results".

#### Scenario: Pass list matches native
- **WHEN** the optimizer's pass list is compared with the native pass order recorded in the optimizer fixture manifest
- **THEN** every native pass appears once, in native order, with its native name and its status, except where the manifest records a departure with the change that made it

#### Scenario: Factorization follows distinct removal
- **WHEN** the pass list is read
- **THEN** the factorization rewrite runs after the aggregate-key-dependency pass and the unnecessary-distinct removal, so no flatten is placed for a removed distinct, and in the default sequence it runs before the unnecessary-order-by removal, as in `v0.22.1`

#### Scenario: Departing sequence keeps results
- **WHEN** a test optimizes the 30 benchmark queries with a sequence that repeats a pass or moves one to a later position, keeping the semantic ordering constraints
- **THEN** every optimized plan passes the checkpoints, returns the reference result, and has the same explain text and trace on every run

#### Scenario: A configured sequence keeps the default order
- **WHEN** the pass list of a database with one opt-in rule and one user rule enabled is compared with the default sequence
- **THEN** removing the two rules from it gives the default sequence in its order

### Requirement: Validation checkpoints
Validation SHALL run at the flatten-free checkpoint right before factorization reconstruction, at the after-factorization checkpoint after it, and before physical mapping at the end. Checkpoints belong to positions in the sequence, not to pass objects: a replaced pass keeps its position's checkpoint, and a pass inserted after a checkpointed position runs before that checkpoint.

#### Scenario: Checkpoints run
- **WHEN** a test pass inserted after factorization reconstruction removes a flatten-required operator's input flatness
- **THEN** the after-factorization checkpoint rejects the plan and names that pass

#### Scenario: Flatten-free checkpoint runs
- **WHEN** a test pass inserted before factorization reconstruction leaves a flatten in the plan
- **THEN** the flatten-free checkpoint rejects the plan and names that pass

### Requirement: Pass trace
Each optimization SHALL produce a deterministic trace that lists every pass in order with its status, whether it changed the plan, and one reason line per decision it took or declined. A pass changes the plan exactly when it returns a different root. Placeholders always report unchanged.

#### Scenario: Unchanged pass
- **WHEN** a pass whose rules match nothing runs
- **THEN** it returns the same root object and the trace reports it as unchanged

#### Scenario: Decision reasons
- **WHEN** benchmark query 3 is optimized
- **THEN** the trace records the primary-key scan choice with its index mode, and each SIP decision with its direction or the rule that declined it

#### Scenario: Deterministic trace
- **WHEN** a benchmark query is optimized repeatedly and concurrently with equal statistics
- **THEN** every result has identical explain text, estimates, and trace

### Requirement: Placeholder passes are disclosed
A native pass not yet implemented SHALL be present in the sequence as a placeholder that returns its input unchanged. The optimizer support output SHALL list each placeholder by its native name. A placeholder MUST NOT be reported as implemented, and it MUST be used only where skipping the pass preserves query results.

#### Scenario: Placeholders listed
- **WHEN** the optimizer support entries are read
- **THEN** each native pass has exactly one entry, marked implemented, partial, or placeholder, matching the status the pass reports in the trace, where a partial entry lists its placeholder sub-rules, the placeholder entries include the unwind, foreign-join, order-by pushdown, and aggregate-key dependency passes, and the group-key predicate and correlated-subquery passes are implemented

#### Scenario: Placeholder preserves results
- **WHEN** a benchmark plan is optimized with every placeholder pass
- **THEN** the interpreter returns the reference result

### Requirement: Statistics snapshot
The optimizer SHALL read statistics only from an immutable snapshot. The snapshot holds node-table cardinalities, distinct-value counts per property, primary-key uniqueness, primary-key index access mode, and relationship degree statistics per stored direction. Min/max values are absent in this stage.

#### Scenario: Statistics from the fixture database
- **WHEN** statistics are collected from the benchmark fixture database
- **THEN** each node-table cardinality and relationship row count equals the fixture manifest's count, and each entry is marked as native

### Requirement: Statistics provenance
Every table entry and every per-column distinct-value entry SHALL state whether it came from native data or a disclosed heuristic. A column without a persisted HyperLogLog has an empty distinct-value entry marked as heuristic.

#### Scenario: Missing distinct count
- **WHEN** a property has no native distinct-value count
- **THEN** an equality filter on it is estimated with the native fallback selectivity, and the trace reports the heuristic

#### Scenario: Column without HyperLogLog
- **WHEN** a column of a table with statistics has no persisted HyperLogLog
- **THEN** its distinct-value entry is empty and marked as heuristic, an equality filter on it keeps its input cardinality as native does, and the trace reports the heuristic

### Requirement: Missing and stale statistics
Statistics SHALL be tagged with the snapshot they were collected for. When statistics are missing, or tagged with a different snapshot, the optimizer SHALL keep the planner's reference join order, attach no estimates, take no cardinality-based SIP decision, and still apply every rewrite that does not need cardinalities. The trace SHALL report the statistics as missing or stale.

#### Scenario: No statistics
- **WHEN** a benchmark query is optimized without statistics
- **THEN** its join encoding equals the reference plan's, it carries no estimates, rewrites that need no cardinality are applied, and the trace reports missing statistics

#### Scenario: Stale statistics
- **WHEN** statistics tagged with a different snapshot are supplied
- **THEN** the result equals the result without statistics, and the trace reports stale statistics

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

### Requirement: Planner SIP prohibitions
After choosing join order, the optimizer SHALL apply the SIP prohibitions native's planner sets from cardinalities: `PROHIBIT_PROBE_TO_BUILD` on a hash join whose probe cardinality exceeds `SIP_RATIO` (5) times its build cardinality, and `PROHIBIT_PROBE_TO_BUILD` on an intersection where the same holds for any build, as `v0.22.1` does.

#### Scenario: Prohibition from cardinalities
- **WHEN** a hash join's estimated probe cardinality is more than five times its build cardinality
- **THEN** its SIP position is `PROHIBIT_PROBE_TO_BUILD` before the SIP pass runs

#### Scenario: Over-ratio intersection
- **WHEN** an intersection's probe cardinality is more than five times the cardinality of one of its builds
- **THEN** its SIP position is `PROHIBIT_PROBE_TO_BUILD`, not `PROHIBIT`

### Requirement: Boolean folding
The optimizer SHALL constant-fold `NOT`, `AND`, and `OR` over literal Boolean and null operands with three-valued logic. A filter that folds to `true` SHALL be removed. A filter that folds to `false` or null SHALL replace its subtree with an empty result that keeps the subtree's schema.

#### Scenario: Contradiction
- **WHEN** a plan filters on `p.lastName = "A" AND false`
- **THEN** the filtered subtree becomes an empty result and the interpreter returns an empty result

#### Scenario: Tautology
- **WHEN** a plan filters on `true OR p.lastName = "A"`
- **THEN** the filter is removed and results are unchanged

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

### Requirement: Primary-key scan selection
For a single-table node scan with a primary-key equality to a constant, the optimizer SHALL choose a primary-key scan when the statistics report the primary-key index mode as `NATIVE` or `REBUILT`. It records that mode, removes the equality filter, and removes the lookup candidate. Under mode `SCAN` or without statistics, the scan and filter SHALL stay, and the trace states why.

#### Scenario: Native primary-key scan
- **WHEN** benchmark query 3 is optimized with a `NATIVE` primary-key index for `Post`
- **THEN** the `post` scan is a primary-key scan with mode `NATIVE`, no filter applies `post.ID`, and the interpreter reads fewer property values than for the reference plan

#### Scenario: Scan fallback
- **WHEN** the same query is optimized with mode `SCAN`
- **THEN** the scan and its filter stay, and the trace reports the scan fallback

### Requirement: Zone-map predicate hints
The optimizer SHALL attach pushed predicates to node scans and extensions for every filter conjunct that the native column-predicate conversion accepts: a comparison of an operator's own property with a literal, in either operand order, and `IS NULL`/`IS NOT NULL`. The filter applying each conjunct SHALL remain.

#### Scenario: Hint attached
- **WHEN** benchmark query 4 is optimized
- **THEN** the scan of `c` carries the pushed predicate `c.length > 100`, and a filter still applies it

#### Scenario: Hint on an extension
- **WHEN** a filter compares a relationship property of an extension with a literal
- **THEN** the extension carries that pushed predicate, and a filter still applies it

#### Scenario: No hint for non-constant comparison
- **WHEN** a filter compares two properties or uses `CONTAINS`
- **THEN** no pushed predicate is attached for it

### Requirement: Projection pushdown
The optimizer SHALL remove from scans and extensions every property that no operator above uses, after the other pushdowns have run. Internal IDs needed by joins, masks, or results SHALL stay.

#### Scenario: Key property no longer read
- **WHEN** benchmark query 3 is optimized with a primary-key scan of `post`
- **THEN** the `post` scan no longer reads `post.ID`, and the interpreter reads fewer property values

### Requirement: Limit pushdown into distinct
When a literal limit sits above a distinct through projections, multiplicity reducers, and accumulates only, as native does, the optimizer SHALL record the skip and limit on the distinct. The limit operator SHALL remain. When skip plus limit overflows, nothing is recorded and the trace states the overflow.

#### Scenario: Distinct cap
- **WHEN** benchmark query 5 is optimized
- **THEN** its distinct carries limit 10, the `LIMIT 10` operator remains, and the interpreter returns a result that the naive evaluator accepts

### Requirement: Semi-mask SIP selection
For each hash join not marked `PROHIBIT` whose probe child is not an accumulate, the optimizer SHALL apply native build-to-probe SIP to an inner join when the build side has a filter or index scan or the probe cardinality exceeds `SIP_RATIO` times the build's. Otherwise, unless marked `PROHIBIT_PROBE_TO_BUILD`, it SHALL apply probe-to-build SIP to an inner, left, mark or count join when native probe qualification holds and the probe is the smaller side. Only an inner join SHALL get build-to-probe SIP. An intersection marked `PROHIBIT_PROBE_TO_BUILD` SHALL get `v0.22.1` build-to-probe maskers on its probe side's node scans. Divergence from native: a masker targets every plain scan of its key node on the probe side, so where native masks only the scans no other masker targets, the build's masker SHALL be declined and the trace SHALL name the reason; results are unchanged.

#### Scenario: Filtered build masks the probe
- **WHEN** benchmark query 1 is optimized with fixture statistics
- **THEN** each hash join whose build side filters on a name has build-to-probe SIP with a semi masker keyed on the join node, and its targets are scans of that node on the probe side

#### Scenario: SIP reduces work
- **WHEN** benchmark plans with SIP and the same plans without SIP run on seeded graphs where the build side filters keys
- **THEN** both return the reference result, and the SIP plans produce strictly fewer probe-scan rows or expanded edges

#### Scenario: Prohibited join
- **WHEN** a hash join is marked `PROHIBIT`
- **THEN** no semi masker is added for it and the trace names the prohibition

#### Scenario: Intersection build-to-probe masks
- **WHEN** a cyclic benchmark query is optimized and its chosen plan has an intersection marked `PROHIBIT_PROBE_TO_BUILD`
- **THEN** the intersection's probe-side node scans carry the build-to-probe semi maskers native `v0.22.1` places, as recorded in the optimizer fixture manifest

#### Scenario: Left join with a filtered build side
- **WHEN** an unnested optional leg whose build side filters is optimized with statistics
- **THEN** no semi masker is placed on the left join's probe side, and the result equals the plan without SIP

#### Scenario: Left join with a small probe side
- **WHEN** an unnested optional leg whose probe side is estimated smaller than its build side is optimized with statistics
- **THEN** it gets native probe-to-build SIP, and the result equals the plan without SIP for 1 and 3 workers

#### Scenario: Correlated leg keeps the solver's SIP
- **WHEN** a correlated expressions-scan optional leg or subquery is optimized
- **THEN** the SIP pass adds no semi masker for its join

#### Scenario: Mark join with a filtered build side
- **WHEN** an unnested `EXISTS` subquery whose build side filters is optimized with statistics
- **THEN** no semi masker is placed on the mark join's probe side, and the result equals the plan without SIP

#### Scenario: Mark and count joins with a small probe side
- **WHEN** an unnested `EXISTS` subquery and an unnested `COUNT` subquery whose probe sides are estimated smaller than their build sides are optimized with statistics
- **THEN** each gets native probe-to-build SIP, and each result equals the plan without SIP for 1 and 3 workers

#### Scenario: Partially masked intersection probe
- **WHEN** an intersection marked `PROHIBIT_PROBE_TO_BUILD` has a probe-side scan of a build key that another masker already targets
- **THEN** no build-to-probe masker is placed for that key, the trace names the declined mask, and the result equals the plan without SIP

### Requirement: Semi-mask targets and thresholds
Semi-mask targets SHALL be plain node scans of the key node and extensions whose neighbour is the key node, in the opposite subtree. Primary-key scans MUST NOT be targets. For probe-to-build SIP, extension targets SHALL be dropped when the cardinality native compares with `MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP` (`10000`) is below it, and a dropped extension MUST NOT be targeted by the recorded semi masker. Intersections SHALL get only probe-to-build node-scan masks.

#### Scenario: Index scan is not a target
- **WHEN** the only scan of the key node in the opposite subtree is a primary-key scan
- **THEN** no semi masker is added and the trace reports that no target exists

#### Scenario: Small extension is not a target
- **WHEN** probe-to-build SIP applies and the build side extends to the key node once above and once below the threshold
- **THEN** the semi masker targets only the extension above the threshold, and results are unchanged

### Requirement: Top-k rewrite
The optimizer SHALL fold a literal `LIMIT` above a multiplicity reducer above an optional projection above an order-by into that order-by as its skip and limit, as native `TopKOptimizer` does. A limit without a count SHALL stay.

#### Scenario: Benchmark top-1
- **WHEN** benchmark queries 11, 17, and 19 are optimized
- **THEN** each order-by carries limit 1, no `LIMIT` or multiplicity reducer remains above it, and the interpreter returns the reference sequence

### Requirement: Redundant work removal
The optimizer SHALL drop the side of an inner hash join that is a bare node scan with no properties. It SHALL also remove an order-by under a keyless aggregate whose aggregates are all `COUNT(*)`, with no filter between them, keeping any top-k limit as a limit above a multiplicity reducer. Each removal follows the native `v0.22.1` conditions.

#### Scenario: Bare join side dropped
- **WHEN** a hash join's build side is a plain scan of a node with no properties
- **THEN** that side is dropped and the interpreter returns the reference result

#### Scenario: Order-by under a keyless aggregate
- **WHEN** an order-by sits under a keyless aggregate of only `COUNT(*)` aggregates, with no filter in between
- **THEN** the order-by is removed, any top-k limit it carried remains as a limit above a multiplicity reducer, and results are unchanged

#### Scenario: Order-by kept for other aggregates or a filter
- **WHEN** an order-by sits under a keyless aggregate with any aggregate other than `COUNT(*)`, or a filter lies between them
- **THEN** the order-by remains

### Requirement: Unnecessary distinct removal
The optimizer SHALL remove a distinct whose keys are internal IDs, or primary keys when the scan covers a single table, over a non-multiplying chain to a plain scan. The pass SHALL run on the unfactorized plan, before the factorization rewrite, as in `v0.22.1`, so a flatten never stands in its chain. A primary key is unique only within its table, so a distinct over a multi-table scan stays; this is a Ladybug4j divergence from native.

#### Scenario: Unnecessary distinct removed
- **WHEN** a statement returns `DISTINCT p.ID` directly from a scan of `p`
- **THEN** the distinct is removed and the interpreter returns the same bag

#### Scenario: Multiplying chain keeps distinct
- **WHEN** benchmark query 8 is optimized
- **THEN** its distinct remains

#### Scenario: Multi-table key keeps distinct
- **WHEN** a statement returns `DISTINCT n.ID` from a scan of an unlabeled `n`
- **THEN** the distinct remains and the interpreter returns the reference result on graphs where tables share ID values

#### Scenario: No flatten is placed for a removed distinct
- **WHEN** a removable distinct is optimized
- **THEN** the optimized plan contains no flatten that only the removed distinct required

### Requirement: Direct relationship count
The optimizer SHALL rewrite a keyless aggregate with one non-distinct `COUNT(*)` or count of the relationship ID, over an extension in one direction from a node scan with no properties, with no filter, into the native `COUNT_REL_TABLE` operator. The relationship must have one label. As native does, it SHALL rewrite a keyless `COUNT(*)` over a filter-free linear chain of single-label extensions into `COUNT_EXTEND_CHAIN`, and the LSQB q9 anti-edge shape into `COUNT_ANTI_EDGE_CHAIN`.

#### Scenario: Direct count
- **WHEN** `MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)` is optimized
- **THEN** the plan root's input is a `COUNT_REL_TABLE` for `knows`, and the interpreter returns the edge count

#### Scenario: Filtered count is not rewritten
- **WHEN** the same statement has a filter on `a`
- **THEN** no `COUNT_REL_TABLE` is created

#### Scenario: Anti-edge chain
- **WHEN** an LSQB q9-shaped query, a two-hop chain with a negated closing edge, an internal-ID inequality and a further hop under `COUNT(*)`, is optimized
- **THEN** the plan root's input is a `COUNT_ANTI_EDGE_CHAIN`, and the count equals the hand count of the test graph

#### Scenario: Anti-edge chain stays a mark join
- **WHEN** the same q9-shaped query also filters a property of the further hop's node
- **THEN** the plan keeps its mark join and `NOT` filter, and the trace names the filter as the condition that declined the anti-edge chain rewrite

#### Scenario: Extend chain
- **WHEN** an LSQB q1-shaped `COUNT(*)` over a chain of seven single-label hops without filters is optimized
- **THEN** the plan root's input is a `COUNT_EXTEND_CHAIN`, the count equals the hand count of the test graph, and no operator enumerates paths

#### Scenario: Filtered chain is not rewritten
- **WHEN** the same chain has a filter on an intermediate node's property
- **THEN** no `COUNT_EXTEND_CHAIN` is created, and the trace names the filter as the declined condition

#### Scenario: Anti-edge chain over a self-loop
- **WHEN** the LSQB q9-shaped query runs over a graph where the negated relationship has a self-loop on a node that closes a two-hop chain at both ends
- **THEN** the count equals the count of the same query planned without the rewrite, so the tuples with equal ends are subtracted once

### Requirement: Existence rewrite
For a keyless aggregate with one `COUNT` or `COUNT(DISTINCT)` consumed only as `> 0`, whose counted expression is `*` or provably non-null, the optimizer SHALL insert a limit of one row below the aggregate. It SHALL then remove the existence candidate. It MUST NOT apply when the counted expression may be null, including a node, relationship or property introduced by an optional match.

#### Scenario: Query 30 early exit
- **WHEN** benchmark query 30 is optimized
- **THEN** its aggregate reads from a `LIMIT 1` over the cycle-closing plan, the existence candidate is gone, and the trace records the existence rewrite

#### Scenario: Existence results
- **WHEN** benchmark queries 21 through 30 run with their optimized plans on seeded graphs with and without a match, including query 30 with and without a self-reply
- **THEN** each returns the reference result

#### Scenario: Early exit saves work
- **WHEN** query 30 runs with its optimized plan and with the reference plan on a seeded graph with many self-replies
- **THEN** both return `true`, and the optimized plan expands strictly fewer edges

#### Scenario: Nullable count
- **WHEN** an aggregate counts a nullable property and is consumed as `> 0`
- **THEN** no limit is inserted and the trace states that the counted expression may be null

#### Scenario: Count of an optional node
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN COUNT(b) > 0` is optimized
- **THEN** no limit is inserted, and the trace states that the counted expression may be null

### Requirement: Factorization after rewrites
The optimizer SHALL strip every flatten first and reconstruct factorization after the rewrites, as native does. A flatten SHALL appear only where an operator's native flatten rule requires it. Flattens that factorization appends above SIP roots are allowed.

#### Scenario: No extra flattens
- **WHEN** an optimized benchmark plan is stripped and reconstructed again
- **THEN** the result is structurally equal to the optimized plan

### Requirement: Estimates on the final plan
The final plan SHALL carry a cardinality and cost estimate for every operator, computed after the last rewrite, when statistics were usable. Costs apply the native cost formulas to the final cardinalities; native keeps only the planner-time plan cost, so final-plan costs are a recorded Ladybug4j divergence. Explain SHALL print them on each operator.

#### Scenario: Estimate lines
- **WHEN** an optimized benchmark plan is explained
- **THEN** every operator has one estimate line, and each operator's cost, the root's included, equals the native cost formulas evaluated by hand over the final cardinalities of its subtree

### Requirement: Optimization preserves results
Every optimized plan SHALL return the same statement result as the reference plan on the seeded in-memory graphs, comparing bags as bags and ordered results as sequences.

#### Scenario: Benchmark equivalence
- **WHEN** each of the 30 benchmark queries runs with its reference plan and with its optimized plan on seeded graphs, including empty tables, nulls, and cycles
- **THEN** every pair returns the same statement result

### Requirement: Measured work savings
A work-savings report SHALL compare interpreter work of each optimized benchmark plan with its reference plan. Work counts rows per operator, property values read, expanded edges, and flattened rows. Statistics SHALL be derived from the same seeded graph. These are logical counts, not physical claims.

#### Scenario: Savings report
- **WHEN** the work-savings test runs every benchmark query on its fixed seeded graph
- **THEN** the counters equal the reviewed golden, queries 3, 21, 26, and 30 each show a strict saving in property values read or expanded edges, and every regression in the golden has a recorded reason

### Requirement: Reviewed work-savings golden
The work-savings report SHALL be a reviewed golden that pins each plan's rows per operator by operator ID and kind. A query regresses when its optimized plan exceeds the reference in any total: rows summed over operators, property values read, expanded edges, or flattened rows. Every regression MUST carry a recorded reason.

#### Scenario: Perturbed golden
- **WHEN** a counter in the reviewed golden is changed, including one operator's rows with the totals unchanged
- **THEN** the test fails

### Requirement: Limit pushdown into recursive extend
When a literal limit sits above an inner hash join whose probe side is a recursive extend, the optimizer SHALL record skip plus limit on the recursive extend, as native `LimitPushDownOptimizer` does. It SHALL do so only when every source the recursive extend runs from matches exactly one build row: the join's build side masks the extend's input node through build-to-probe SIP, or the join was removed. The limit operator SHALL remain.

#### Scenario: Limit reaches the recursive extend
- **WHEN** `MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID LIMIT 5` is optimized
- **THEN** the recursive extend carries limit 5, the `LIMIT 5` operator remains, and the result has 5 rows that the reference interpreter accepts

#### Scenario: Unsafe join keeps the limit above
- **WHEN** the same query is optimized with SIP prohibited for that join
- **THEN** the recursive extend carries no limit and the trace states why

### Requirement: Recursive extends in rewrites
Filter pushdown SHALL treat a recursive extend as a barrier, as native does. The direct relationship count, existence and intersection rewrites MUST NOT apply to a recursive extend. Probe-to-build SIP MUST NOT be chosen for a join whose probe side contains a recursive extend; the optimizer trace SHALL record this divergence from native, which results do not observe.

#### Scenario: Count over a recursive pattern
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is optimized
- **THEN** no `COUNT_REL_TABLE` is created and the interpreter returns the reference count

#### Scenario: Probe-to-build is not chosen
- **WHEN** a recursive pattern's join qualifies for native probe-to-build SIP and not for build-to-probe SIP
- **THEN** no accumulate is added, the trace names the divergence, and results equal the reference

### Requirement: Recursive semi-mask targets
Before plain node scans and extensions, as native `tryApplySemiMask` does, the optimizer SHALL target recursive extends whose bound node is the key node as `RECURSIVE_EXTEND_INPUT_NODE`, and otherwise recursive extends whose neighbour is the key node as `RECURSIVE_EXTEND_OUTPUT_NODE`, in the opposite subtree of the owning join.

#### Scenario: Recursive input node is masked
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is optimized with fixture statistics
- **THEN** the join's build side has a semi masker keyed on `a._ID` with target type `RECURSIVE_EXTEND_INPUT_NODE`, and the recursive extend runs one source

#### Scenario: Recursive output node is masked
- **WHEN** a recursive extend's neighbour node is the key of a hash join whose other side filters that node
- **THEN** the semi masker has target type `RECURSIVE_EXTEND_OUTPUT_NODE`, and the recursive extend emits only rows whose neighbour passes the mask

### Requirement: Group-key predicate pushdown
For a filter above zero or more projections above an aggregate with grouping keys, the optimizer SHALL move every conjunct that reads only grouping keys and calls no random function to filters below the aggregate, and SHALL keep the other conjuncts above it, as native `GroupKeyPredicatePushDownOptimizer` does. A keyless aggregate MUST NOT receive a conjunct.

#### Scenario: Key conjunct moves below the aggregate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a.firstName AS name, COUNT(*) AS c WHERE name = 'Jan' AND c > 1 RETURN name, c` is optimized
- **THEN** a filter `a.firstName = 'Jan'` applies below the aggregate, filter pushdown then moves it to the scan of `a`, the filter `c > 1` stays above the projection, and results are unchanged

#### Scenario: Keyless aggregate keeps its filter
- **WHEN** `MATCH (a:Person) WITH COUNT(*) AS c WHERE c > 100 RETURN c` is optimized over a table of fewer than 100 rows
- **THEN** the filter stays above the aggregate and the result is empty, not one row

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

### Requirement: Nested limits
When a limit lies below another limit through operators the limit pushdown passes, the lower limit SHALL keep its own skip and SHALL cap its count at the upper limit's skip plus limit when that is smaller, as native `LimitPushDownOptimizer` does. A distinct below the lower limit SHALL be capped from the combined values. An unknown or overflowing upper demand leaves no cap.

#### Scenario: Return limit over a WITH limit
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.firstName AS name LIMIT 10 RETURN name LIMIT 3` is optimized
- **THEN** the distinct carries limit 3, both limit operators remain, and the result has 3 rows

### Requirement: Semi masks stay above operators that keep rows by position
The hash-join semi-mask pass MUST NOT place a mask on a scan or extension below a limit, a skip, an order-by with a limit, or a distinct capped at a number of groups, because filtering their input changes which rows they keep. This diverges from native `v0.22.1`, whose pass masks a scan below a `WITH ... ORDER BY ... LIMIT` and returns other rows; the divergence is recorded in `fixtures/native-v49/provenance/with-clause-native-facts.md`.

#### Scenario: Top-k of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id` runs on the graph-values fixture database
- **THEN** it returns the likes of the first 30 persons (6 rows), where native `v0.22.1` returns the first 30 persons that like a `Q` (30 rows)

#### Scenario: Skip and limit of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id SKIP 5 LIMIT 10 MATCH (a)-[:L]->(o:O) RETURN a.id` runs over an in-memory graph where only every fifth person has an `L` edge, with statistics that choose a build-to-probe semi mask
- **THEN** the result is the persons 5 and 10, with 1 and 3 workers

### Requirement: Correlated subquery unnest solver
The `CorrelatedSubqueryUnnestSolver` pass SHALL run at its native position, as native does. For each hash join whose probe child is an accumulate, it SHALL set the dependency to `BUILD_DEPENDS_ON_PROBE` and the direction to `PROBE_TO_BUILD`. It SHALL link every expressions scan in the build side to that accumulate, then solve the accumulate's child with the enclosing accumulate. This SHALL hold for left, mark and count joins alike. An expressions scan left without an accumulate SHALL fail as a planner invariant violation.

#### Scenario: Correlated optional leg is linked
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is optimized
- **THEN** the left join carries `BUILD_DEPENDS_ON_PROBE` and `PROBE_TO_BUILD`, its build side's expressions scan reads the probe side's accumulate, and the trace reports the pass as implemented

#### Scenario: Chained correlated legs
- **WHEN** two chained correlated optional legs are optimized
- **THEN** each expressions scan is linked to the accumulate of its own join, never to the other's

#### Scenario: Correlated subqueries are linked
- **WHEN** a correlated expressions-scan `EXISTS` subquery and a correlated expressions-scan `COUNT` subquery are optimized
- **THEN** each join carries `BUILD_DEPENDS_ON_PROBE` and `PROBE_TO_BUILD`, and its expressions scan reads its own probe side's accumulate

#### Scenario: Nested correlated subqueries
- **WHEN** a correlated subquery nested in a correlated subquery is optimized
- **THEN** each expressions scan is linked to the accumulate of its own join

#### Scenario: Unlinked expressions scan
- **WHEN** a hand-built plan has an expressions scan outside the build side of a hash join over an accumulate
- **THEN** the pass fails with a planner invariant error, never a user diagnostic

### Requirement: Optional cross products stop filter push-down
Filter push-down SHALL treat an `OPTIONAL_` cross product as a barrier: predicates above it stay above it, and its children restart push-down with no predicates. It MUST NOT push a predicate into either child of an `OPTIONAL_` cross product, and MUST NOT replace one with a hash join. A `REGULAR` cross product keeps its native push-down and replacement.

#### Scenario: Predicate over the optional side stays above
- **WHEN** a plan with a filter on the build side's variable directly above an `OPTIONAL_` cross product is optimized
- **THEN** the filter stays above the cross product, and the cross product keeps its `OPTIONAL_` type

### Requirement: Rewrites respect null extension
Every rewrite SHALL treat a build column of a `LEFT` join, and a column of an `OPTIONAL_` accumulate or cross product, as possibly null, as native `canBeNull` does. The removal of a bare inner-join side MUST NOT apply when the kept side's join key may be null. Limit push-down SHALL stop at a `LEFT` join. Projection push-down SHALL prune unused `LEFT` build properties but not node internal IDs, keep what an expressions scan reads in its accumulate, and leave `OPTIONAL_` accumulates unchanged.

#### Scenario: Bare side over an optional key kept
- **WHEN** a hand-built plan whose inner hash join has a bare node scan of `b` as one side, and a left join that adds `b._ID` as a build column as the other, is optimized
- **THEN** the inner join is not removed, and the result equals the unoptimized plan's

#### Scenario: Limit stops at a left join
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID LIMIT 3` is optimized
- **THEN** no limit is pushed below the left join

#### Scenario: Unused optional payload pruned
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID` is optimized
- **THEN** the left join carries no build property payload, its node internal IDs stay, and the result still holds one row per match and one per unmatched person

### Requirement: Mark and count joins in rewrites
Every rewrite SHALL treat `MARK` and `COUNT` joins as native passes do. Neither join SHALL be removed by redundant-join removal, and neither produces nulls in native's `canBeNull`. Limit push-down and group-key predicate push-down SHALL stop at either join. Filter push-down SHALL keep a predicate over the mark or count above its join. Projection push-down SHALL project no payload of a mark join's build side, and SHALL treat a count join's build side as an inner join's.

#### Scenario: Mark join kept
- **WHEN** `MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID` is optimized
- **THEN** the mark join remains, and the result equals the unoptimized plan's

#### Scenario: Limit stops at a mark join
- **WHEN** `MATCH (a:Person) WHERE NOT (a)-[:knows]->(:Person) RETURN a.ID LIMIT 3` is optimized
- **THEN** no limit is pushed below the mark join, and the result holds three people without a `knows` edge

#### Scenario: Predicate over the mark stays above
- **WHEN** a plan filtering on `NOT` of a mark is optimized
- **THEN** the filter stays above its mark join

#### Scenario: Every pass preserves subquery results
- **WHEN** every prefix of the native pass sequence, completed by factorization, runs over unnested, correlated, nested, negated and count subquery plans on seeded graphs with and without statistics
- **THEN** each result equals the unoptimized plan's interpreter result

### Requirement: Timestamp zone-map hints
A comparison of a timestamp property with a timestamp constant of the same type, including a constant folded from `timestamp('…')` or a cast of a string constant, SHALL become a pushed predicate under "Zone-map predicate hints", as native converts it. A comparison whose property side carries a cast SHALL get no pushed predicate.

#### Scenario: Window on an extension
- **WHEN** `MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2024-06-01 00:00:00') AND t.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)` is optimized
- **THEN** the extension carries both pushed predicates over `t.ts`, and filters still apply them

#### Scenario: Cast property side
- **WHEN** a filter compares a `DATE` property with a `TIMESTAMP` constant
- **THEN** no pushed predicate is attached for it, because the property is cast to `TIMESTAMP`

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

### Requirement: Native join-order transitions with intersections
By default, cost-based join-order enumeration SHALL offer exactly the transitions native `v0.22.1` `plan_join_order.cpp` offers: extensions as `isNodeSequentialOnPlan` allows, hash joins below the subgraph's maximum retained cost, and no seeded reference plan. A change MAY offer further transitions, or relax a native gate, when its design records why, with measurements of the plans the transitions change; every recorded workload shape SHALL then still pass "Native join order on recorded workload shapes". Enumeration SHALL offer native's worst-case optimal intersections, which the processor executes.

#### Scenario: Unfiltered chains are not continued
- **WHEN** a query graph is enumerated with a cost model and the default transitions, and a plan scans `a`, then extends to `b` with no filter below the outermost extension
- **THEN** no plan extends further from `b` on top of it

#### Scenario: Hash-join candidates are gated by the subgraph's maximum cost
- **WHEN** a hash-join candidate is offered for a subgraph during cost-based enumeration with the default transitions
- **THEN** it is added only when native `computeHashJoinCost` over its unflattened inputs, with the output estimated on them, is below the subgraph's maximum retained cost, read once before the subgraph's candidates; a candidate for a subgraph without plans is compared with the largest cost

#### Scenario: Cycles close through intersections
- **WHEN** benchmark query 30 is enumerated with a cost model and fixture statistics
- **THEN** the chosen plan closes its cycle through an intersection on native `v0.22.1`'s intersect node `c` over builds keyed by `creator` and `post`, and it returns the reference result

#### Scenario: An added transition is guarded
- **WHEN** a change offers a transition that native does not offer
- **THEN** its design records measurements of the plans the transition changes, and every recorded workload shape's chosen plan still costs no more than native's recorded plan and is no slower in measured time

### Requirement: Secondary index scan selection
For a single-table node scan that stays a plain scan after the primary-key choice, the optimizer SHALL rewrite it into a secondary index scan as native `v0.22.1` filter push-down does. The rewrite uses the first equality conjunct, in written order, between a non-primary-key property of the scanned node and a constant, when that property has a non-primary ART index that the statistics report as `NATIVE` or `REBUILT`. It removes that conjunct, keeps every other conjunct, and leaves the cardinality estimate unchanged. Otherwise the scan and its filter SHALL stay, and the trace states why.

#### Scenario: First name of LDBC query 29
- **WHEN** query 29 (`Person {firstName: "Justine"}` and `lastName`) is optimized with a native `Person_firstName_art` index
- **THEN** the `p` scan is a secondary index scan on that index with key `"Justine"`, and `lastName` stays a filter

#### Scenario: No index on the property
- **WHEN** a scan's equality property has no ART index, or the statistics report mode `SCAN`
- **THEN** the scan and its filter stay, and the trace says why

### Requirement: Timestamp range selectivity
An ordered comparison of a timestamp property with a folded timestamp literal of the same type SHALL be estimated from the column's persisted range under "Native cardinality estimation", with the literal converted to the column's physical unit (microseconds for `TIMESTAMP` and `TIMESTAMP_TZ`, the type's own unit for `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS`), as native `v0.22.1` `literalToDouble` does.

#### Scenario: Window on a timestamp node property
- **WHEN** a filter `p.createdAt >= timestamp('2024-06-01 00:00:00')` is estimated and `createdAt` has a persisted range
- **THEN** the selectivity is the fraction of that range at or above the literal's microseconds, and the estimate equals native's for the same query

#### Scenario: Cast property side
- **WHEN** a filter compares a `DATE` property with a `TIMESTAMP` literal
- **THEN** the estimate equals native's, which strips the cast and compares the column's days with the literal's microseconds, as the optimizer fixture's `range-date-timestamp-literal` case records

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

### Requirement: Interval predicates use no statistics
A comparison over an `INTERVAL` property SHALL get no pushed zone-map predicate and no range-based selectivity estimate, because native `v0.22.1` stores placeholder statistics for the type. The filter SHALL stay in the plan.

#### Scenario: No pushed predicate
- **WHEN** `MATCH (a)-[t:R]->(b) WHERE t.i > interval('1 day') RETURN count(*)` is optimized
- **THEN** the extension carries no pushed predicate over `t.i`, and a filter applies the comparison

#### Scenario: No range estimate
- **WHEN** a filter `n.i >= interval('1 day')` is estimated
- **THEN** the estimate uses the default selectivity for a comparison without a range, and reads no persisted minimum or maximum

### Requirement: Windowed extend access path
With temporal adjacency `AUTO` or `EAGER`, an extend that owns a range conjunct on a supported relationship property SHALL plan the temporal adjacency when the conjunct's estimated pass fraction is at most the recorded threshold, or when a bound is a parameter. The choice SHALL change no row, and `EXPLAIN` SHALL show it on the extend as `adjacency=REBUILT(<property>)`.

#### Scenario: Narrow window
- **WHEN** an extend owns `t.ts >= timestamp('2024-10-01') AND t.ts < timestamp('2024-10-03')` on a timestamp property and temporal adjacency is `AUTO`
- **THEN** its `EXPLAIN` line shows `adjacency=REBUILT(ts)` and the query returns the rows of the plain extend

#### Scenario: Whole-range window
- **WHEN** the estimated pass fraction of the owned range is above the threshold, such as a window over the whole year of the data
- **THEN** the extend reads every edge and its `EXPLAIN` line shows no adjacency

#### Scenario: Predicate not owned
- **WHEN** the range conjunct stays in a filter above the extend, because it reads a sibling list or may raise before it
- **THEN** no temporal adjacency is planned for that extend

### Requirement: Time-respecting path rewrite
Before planning, the planner SHALL move each recognized, error-free time-respecting conjunct of a `MATCH` predicate onto its recursive relationship's extend, so a path read only by those conjuncts is not tracked. The rewrite SHALL leave the bound statement unchanged and every other conjunct in place.

#### Scenario: The path-property probe disappears
- **WHEN** c01 is planned
- **THEN** the plan has no `PATH_PROPERTY_PROBE`, no path build sides and no `FILTER` over the path, and its `RECURSIVE_EXTEND` carries the condition

#### Scenario: Endpoint filters stay
- **WHEN** c03 (`a.id < 1000`) is planned
- **THEN** the `a.id` conjunct is still applied to the scan of `a`, and the extend carries the time-respecting condition

### Requirement: Result form of a time-respecting extend
The optimizer SHALL mark a rewritten extend only when every consumer is insensitive to row multiplicity: a distinct projection, or an aggregate whose every function is `DISTINCT`, `min` or `max`. It SHALL mark it distinct-sources when nothing above reads its neighbour node or length, and distinct-endpoints otherwise. Every other extend SHALL stay unmarked.

#### Scenario: Class C forms are marked
- **WHEN** c01, c02 and c03 are explained
- **THEN** c01's `RECURSIVE_EXTEND` line shows `form=distinct-sources`, c03's shows `form=distinct-endpoints`, and c02's shows no form

#### Scenario: Row-counting consumers keep the walks
- **WHEN** a marked form is changed to `count(*)`, to `sum(b.id)`, or to a `LIMIT` below its `DISTINCT`
- **THEN** the extend is unmarked and the result equals enumerate-then-filter

### Requirement: Operators between an extend and its consumer
The result-form analysis SHALL look only through operators whose output, as a set of rows, depends only on their input as a set: filters, projections, node property reads, flattens, and inner and optional hash joins. Any other operator between the extend and the consumer, including `LIMIT` and `SKIP`, SHALL leave the extend unmarked.

#### Scenario: Endpoint property read through a filter
- **WHEN** c03 with an added `WHERE b.id > 5` is explained
- **THEN** its extend shows `form=distinct-endpoints` and the result equals enumerate-then-filter

#### Scenario: An unknown operator blocks the mark
- **WHEN** a `SKIP` or an `ORDER BY ... LIMIT` sits between a time-respecting extend and its `DISTINCT`
- **THEN** the extend is unmarked
