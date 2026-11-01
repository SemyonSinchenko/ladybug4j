# Spec Delta

## MODIFIED Requirements

### Requirement: Native pass order
The optimizer SHALL run the native `v0.22.1` `Optimizer::optimize` passes in native order. Each pass is implemented, partial, or a placeholder. Optimizer-specific steps SHALL sit at fixed, documented positions in this sequence.

#### Scenario: Pass list matches native
- **WHEN** the optimizer's pass list is compared with the native pass order recorded in the optimizer fixture manifest
- **THEN** every native pass appears once, in native order, with its native name and its status

#### Scenario: Factorization follows distinct removal
- **WHEN** the pass list is read
- **THEN** the factorization rewrite runs after the aggregate-key-dependency pass and the unnecessary-distinct removal, and before the unnecessary-order-by removal, as in `v0.22.1`, so no flatten is placed for a removed distinct

### Requirement: Native cardinality estimation
Cardinality estimates SHALL follow the native `v0.22.1` estimator: node-domain scans, primary-key scans of one row, equality selectivity `1/NDV` or `0.01`, ordered comparisons of a single-label property with a folded literal from the column's persisted range, other predicates `0.1`, extension rates from relationship degree statistics, node-ID hash-join and intersection formulas, flattening by group multiplier, and aggregate key domains. Estimates saturate instead of overflowing.

#### Scenario: Native estimates agree
- **WHEN** the optimizer estimates the queries listed in the optimizer fixture manifest against the fixture database
- **THEN** each estimate equals the native estimate recorded for the same query and operator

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
Plan cost SHALL follow the native `v0.22.1` cost model: scans cost nothing, an extension adds input and output cardinality, a hash join adds probe cardinality, output cardinality, and the build penalty times the build's flat key cardinality, an intersection adds probe cardinality and build costs, a cross product adds both cardinalities, and a primary-key lookup join adds its number of probes to the outer plan's cost. Costs are non-negative and saturate.

#### Scenario: Cost formulas
- **WHEN** a test computes the cost of hand-built scan, extend, hash-join, intersect, cross-product, and primary-key lookup-join plans with fixed statistics
- **THEN** each cost equals the native formula evaluated by hand with the cited constants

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
- **THEN** the optimizer offers a primary-key lookup join costing the outer cost plus the number of probes, it competes with the hash-join candidates under the same retention, and the chosen plan costs the same as the native plan recorded in the optimizer fixture manifest; when the two differ only by how an exact cost tie was broken, native's plan is among the enumerated plans at that cost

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

### Requirement: Semi-mask SIP selection
For each inner hash join not marked `PROHIBIT`, the optimizer SHALL apply native build-to-probe SIP when the build side has a filter or index scan or the probe cardinality exceeds `SIP_RATIO` times the build's. Otherwise, unless marked `PROHIBIT_PROBE_TO_BUILD`, it SHALL apply probe-to-build SIP when native probe qualification holds and the probe is the smaller side. An intersection marked `PROHIBIT_PROBE_TO_BUILD` SHALL get `v0.22.1` build-to-probe maskers on its probe side's node scans.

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
