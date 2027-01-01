# cost-model Specification

## Purpose

Defines how the optimizer estimates cardinality and cost and chooses join orders: the statistics snapshot it reads, the default estimator and cost formulas, enumeration transitions and limits, cost-aware retention, and the estimates attached to the final plan.

## Requirements

### Requirement: Statistics snapshot and provenance
The optimizer SHALL read statistics only from an immutable snapshot tagged with the database snapshot it was collected for: node-table cardinalities, distinct-value counts per property, persisted column minimum and maximum, primary-key uniqueness, index access modes, degree statistics per stored direction, and, only when a switched-on rule reads them, degree moments per node table (per stored direction bound to it the degree sum, and per direction pair the sum over nodes of the degree product), and, only when a switched-on rule reads them, sampled counts per cycle shape of the statement, absent for a shape that could not be counted. Every table and distinct-value entry SHALL state whether it came from native data or a disclosed heuristic; a column without a persisted HyperLogLog has an empty heuristic entry.

#### Scenario: Statistics from the fixture database
- **WHEN** statistics are collected from the benchmark fixture database
- **THEN** each node-table cardinality and relationship row count equals the fixture manifest's count, and each entry is marked as native

#### Scenario: Missing distinct count
- **WHEN** a property has no native distinct-value count
- **THEN** an equality filter on it is estimated with the fallback selectivity, and the trace reports the heuristic

#### Scenario: Column without HyperLogLog
- **WHEN** a column of a table with statistics has no persisted HyperLogLog
- **THEN** its distinct-value entry is empty and marked as heuristic, an equality filter on it keeps its input cardinality, and the trace reports the heuristic

#### Scenario: Degree moments only when read
- **WHEN** statistics for a `Person`-`knows` statement are collected from the benchmark fixture database without and with `DegreeMomentEstimates`
- **THEN** the first snapshot has no degree moments, and the second has `Person`'s, whose `knows` forward and backward sums equal those directions' row counts

#### Scenario: Cycle counts only when read
- **WHEN** statistics for a `knows` triangle are collected from the benchmark fixture database without and with `ClosureSampleEstimates`
- **THEN** the first snapshot has no cycle counts, and the second has one count, under the triangle's key, equal to the triangle's `count(*)`, since a sample covering its start table counts exactly

### Requirement: Missing and stale statistics
When statistics are missing or tagged with a different snapshot, the optimizer SHALL keep the planner's reference join order, attach no estimates, take no cardinality-based SIP decision, and still apply every rewrite that needs no cardinalities. The trace SHALL report the statistics as missing or stale.

#### Scenario: No statistics
- **WHEN** a query is optimized without statistics
- **THEN** its join encoding equals the reference plan's, it carries no estimates, rewrites that need no cardinality are applied, and the trace reports missing statistics

#### Scenario: Stale statistics
- **WHEN** statistics tagged with a different snapshot are supplied
- **THEN** the result equals the result without statistics, and the trace reports stale statistics

### Requirement: Cardinality estimation
The default estimator SHALL follow the native `v0.22.1` estimator: node-domain scans, one-row primary-key scans, equality selectivity `1/NDV` or `0.01` (the `NDV` of the left operand, or of the right one when the left is a literal or parameter, so `'x' = n.p` is priced as `n.p = 'x'`; native reads the left operand only, and this departure applies to no query of the fixture manifest), range selectivity under "Range selectivity", other predicates `0.1`, extension rates from degree statistics, node-ID hash-join and intersection formulas, flattening by group multiplier, and aggregate key domains. Planning estimates SHALL cap a constant `LIMIT k`, plain or top-k, at the smaller of its child's estimate and `k` (at least one); final-plan estimates SHALL be `k`. The planning cap departs from native, whose planning keeps the child's cardinality. Estimates SHALL be deterministic and saturate; the fixture manifest records every case that departs from native.

#### Scenario: Estimates agree with the fixture
- **WHEN** the optimizer estimates the queries listed in the optimizer fixture manifest against the fixture database
- **THEN** each estimate equals the native estimate recorded for the same query and operator, or the expected estimate recorded for a case marked as a departure

#### Scenario: Saturation
- **WHEN** an estimate's product exceeds the largest non-negative 64-bit value
- **THEN** the estimate is the largest value and no exception or negative value occurs

#### Scenario: Quotient of an overflowing product
- **WHEN** a hash-join or intersection product exceeds the largest 64-bit value but its quotient by the key domains does not
- **THEN** the estimate is the exact quotient, not the saturated product divided by the domains

#### Scenario: Planning caps a limit
- **WHEN** a plan with `ORDER BY … SKIP 3 LIMIT 7` over a 300,000-row cross product, and one with `LIMIT 7` over a two-row aggregate, are estimated in planning and final mode
- **THEN** the first limit's estimate is 7 in both modes, and the second's is 2 in planning mode and 7 in the final plan

#### Scenario: A literal-first comparison is priced as written property first
- **WHEN** each of the 30 benchmark queries whose text has a property equality with a literal is optimized with that equality written literal first, with the statistics of a seeded graph
- **THEN** its join encoding equals the original's and it returns the original's rows

### Requirement: Range selectivity
An ordered comparison of a single-label property with a folded literal of a type with persisted statistics (possibly through binder-inserted casts, either operand order) SHALL use the fraction of the column's persisted range `[min, max]` on the satisfying side, clamped to `[0, 1]`, at least one row; a timestamp literal is converted to the column's physical unit. A parameter, non-literal, missing range or `INTERVAL` property SHALL use `0.1` and read no range.

#### Scenario: Range selectivity from column statistics
- **WHEN** `p.x > c`, `p.x >= c`, `p.x < c`, `p.x <= c` or a mirrored form compares a property whose range has `min < max` with a folded literal
- **THEN** the selectivity is `(max - c) / (max - min)` for greater-than forms and `(c - min) / (max - min)` for less-than forms, clamped to `[0, 1]`, and the estimate is the child cardinality times it truncated, at least one row

#### Scenario: Single-valued column decides the predicate
- **WHEN** the same filter meets a column whose persisted minimum equals its maximum
- **THEN** the selectivity is 1 if that value satisfies the comparison and 0 otherwise, and the estimate is at least one row

#### Scenario: No range keeps the fixed selectivity
- **WHEN** the ordered comparison uses a parameter or a non-literal operand, or the column has no persisted range, or the property is an `INTERVAL`
- **THEN** the selectivity is `0.1`, and no persisted minimum or maximum is read

#### Scenario: Timestamp ranges
- **WHEN** `p.createdAt >= timestamp('2024-06-01 00:00:00')` is estimated over a persisted range, and a `DATE` property is compared with a `TIMESTAMP` literal
- **THEN** the first uses the range fraction at or above the literal's microseconds (the type's own unit for `TIMESTAMP_SEC`, `_MS`, `_NS`), and the second equals the fixture's `range-date-timestamp-literal` case, comparing the column's days with the literal's microseconds

### Requirement: Cost formulas
The default plan cost SHALL be: scans cost nothing; an extension adds input and output cardinality; a hash join adds probe cardinality, output cardinality and the build penalty times the build's flat key cardinality; an intersection adds probe cardinality and build costs; a cross product adds both cardinalities; a primary-key lookup join adds its number of probes to the outer cost. Costs are non-negative, deterministic and saturate.

#### Scenario: Cost formulas
- **WHEN** a test computes the cost of hand-built scan, extend, hash-join, intersect, cross-product and primary-key lookup-join plans with fixed statistics
- **THEN** each cost equals the formula evaluated by hand with the cited constants

#### Scenario: Cost saturation
- **WHEN** a cost's sum or product exceeds the largest non-negative 64-bit value
- **THEN** the cost is the largest value and no exception or negative value occurs

### Requirement: Recursive extension rate
The cardinality of a recursive extension SHALL be the one-hop rate times the upper bound (at least 1), capped at the relationship count, times the recursive pattern factor (default 100). A recursive probe plan's cost SHALL be the build-side cardinality times the recursive source cost (default 1000).

#### Scenario: Estimate of a recursive extension
- **WHEN** a recursive pattern over `knows` with bounds 1..3 is estimated against the fixture database
- **THEN** its estimate equals the formula computed from the fixture statistics

#### Scenario: Primary-key source of a recursive extend
- **WHEN** `MATCH (p:Person)-[:knows*1..2]->(f:Person)<-[:commentHasCreator]-(m:Comment) WHERE p.ID = <key> RETURN COUNT(*)` is optimized with statistics collected from the fixture database
- **THEN** the recursive extend's bound node is `p`

### Requirement: Cost-based join order
For each query graph the optimizer SHALL enumerate join orders with cost-aware retention, choose the cheapest complete plan (ties keep the first enumerated), and assemble the statement through public plan assembly, reporting truncation in the trace. A single-node join SHALL also offer a primary-key lookup-join candidate when its conditions below hold, costing the outer cost plus the number of probes and competing under the same retention.

#### Scenario: Statistics change the start node
- **WHEN** `(p)<-[:postHasCreator]-(post)` is optimized once with statistics where `Person` is much smaller than `Post` and once with the reverse
- **THEN** the chosen plans start from different node scans, and both return the reference result

#### Scenario: Stable tie-breaking
- **WHEN** two complete plans of a query graph have equal cost
- **THEN** the optimizer chooses the plan enumerated first, on every run

#### Scenario: Lookup join for a small outer side
- **WHEN** an outer side of at most 1,024 flat rows, built only from trusted operators with at most two extends that have degree statistics, joins a bare single-table scan of a node with a primary-key index and unfetched properties, and the probes times the extends' maximum-to-average degree ratio is below the inner cardinality
- **THEN** the lookup-join candidate is offered, and the chosen plan costs no more than the plan recorded in the optimizer fixture manifest under these cost formulas

#### Scenario: Lookup join is not offered outside its conditions
- **WHEN** the outer side exceeds 1,024 flat rows, contains an aggregate or an intersection, has more than two extends, or the inner side is not a bare single-table node scan with properties to fetch
- **THEN** no lookup-join candidate is offered and the plan choice is the same as without the candidate

### Requirement: Join-order transitions
By default, cost-based enumeration SHALL offer these transitions: extensions continue a chain only when a filter lies inside it (on the start scan or below the outermost extension), hash-join candidates only below the subgraph's maximum retained cost, no seeded reference plan, and worst-case optimal intersections. The default transition set is the only one today.

#### Scenario: Unfiltered chains are not continued
- **WHEN** a two-hop path `(a)-[]->(b)-[]->(c)` without predicates is enumerated with a cost model
- **THEN** no complete plan scans `a` and extends to `b` and then to `c`; the second relationship joins through a hash join or a plan that scans `b`

#### Scenario: A filter inside the chain allows continuing it
- **WHEN** a plan scans `a`, extends to `b`, and filters, and then extends to `c`
- **THEN** the enumerator may extend from `b` and from `c` on top of it; a filter on the scan of `a` allows it as well, and a filter above the outermost extension does not

#### Scenario: Hash-join candidates are gated by the subgraph's maximum cost
- **WHEN** a hash-join candidate is offered for a subgraph during cost-based enumeration
- **THEN** it is added only when `computeHashJoinCost` over its unflattened inputs, with the output estimated on them, is below the subgraph's maximum retained cost, read once before the subgraph's candidates; a subgraph without plans compares with the largest cost

#### Scenario: Cycles close through intersections
- **WHEN** the self-reply cyclic pattern is enumerated with a cost model and fixture statistics
- **THEN** the chosen plan closes its cycle through an intersection on node `c` over builds keyed by `creator` and `post`, and it returns the reference result

### Requirement: Recorded workload shapes
For each shape in the optimizer fixture manifest's `database.shapePlans`, the plan chosen under the fixture's statistics SHALL cost no more than the recorded native plan under the default cost formulas; with the default enumeration and cost model it SHALL be the recorded join order and build sides, or an equal-cost plan when the recorded one is enumerated at that cost. A shape whose enumeration truncates at the subgraph limit is checked only for its stated property.

#### Scenario: Interest hop joined, not chained
- **WHEN** the shape `person1-knows->person2-knows->person3-hasInterest->tag` with `person1 <> person3` is optimized with the fixture's statistics and the defaults
- **THEN** both `knows` hops extend from one scan of `person2`, and `hasInterest` joins through a hash join instead of extending once per two-hop path

#### Scenario: Endpoint property without a pattern build
- **WHEN** the fan-in shape that projects a property of the middle node is optimized with the fixture's statistics and the defaults
- **THEN** the plan starts from a scan of the middle node with that property, extends both relationships from it, and does not build the whole pattern keyed by the middle node's ID

#### Scenario: Triangle with location keeps two-hop paths out of hash tables
- **WHEN** the shape of three persons in a `knows` triangle, each located in a city of one country, is optimized with the fixture's statistics
- **THEN** no hash-join build side holds a pattern made only of `knows` relationships with two or more hops

### Requirement: Enumeration limits and retention
Join-order enumeration SHALL plan levels up to the exact-level limit (default 7) exactly and left-deep above, a level accepting at most 128 subgraphs. Retention SHALL keep one plan per factorization key (the flatness of each selected node's group), replaced only by a strictly cheaper plan, ties keeping the incumbent; beyond the key limit (default 16, so at most 17 keys) a new key is rejected. Each rejection SHALL count as traced truncation; duplicate detection equals structural comparison.

#### Scenario: Cap reported
- **WHEN** a level exceeds 128 subgraphs
- **THEN** further subgraphs are rejected and counted as truncation

#### Scenario: Strictly cheaper replaces, ties keep the incumbent
- **WHEN** a test cost model scores two plans with the same factorization key, once with the later strictly cheaper and once with equal cost
- **THEN** retention keeps the later plan in the first case and the first offered plan in the second

#### Scenario: Cheapest complete plan
- **WHEN** `(p)<-[:postHasCreator]-(post)` is enumerated with a test cost model that scores plans starting from a scan of `post` lower
- **THEN** the retained complete plan starts from a scan of `post`, passes the plan validator, and its bindings match the naive evaluator

#### Scenario: Key cap
- **WHEN** a subgraph's retention holds 17 factorization keys and a plan with a new key, a strictly cheaper plan for a kept key, and a not-cheaper plan for a kept key are offered
- **THEN** the first is rejected and counted as truncation, the second replaces the kept plan with 17 keys kept and no truncation, and the third leaves the kept plan

### Requirement: Planner SIP prohibitions
After choosing join order, the optimizer SHALL set `PROHIBIT_PROBE_TO_BUILD` on a hash join whose probe cardinality exceeds the SIP ratio (default 5) times its build cardinality, and on an intersection where the same holds for any build, before the SIP pass runs.

#### Scenario: Prohibition from cardinalities
- **WHEN** a hash join's estimated probe cardinality is more than five times its build cardinality
- **THEN** its SIP position is `PROHIBIT_PROBE_TO_BUILD` before the SIP pass runs

#### Scenario: Over-ratio intersection
- **WHEN** an intersection's probe cardinality is more than five times the cardinality of one of its builds
- **THEN** its SIP position is `PROHIBIT_PROBE_TO_BUILD`, not `PROHIBIT`

### Requirement: Estimates on the final plan
When statistics were usable, the final plan SHALL carry a cardinality and cost estimate for every operator, computed after the last rewrite by applying the cost formulas to the final cardinalities, and explain SHALL print them on each operator.

#### Scenario: Estimate lines
- **WHEN** an optimized plan is explained
- **THEN** every operator has one estimate line, and each operator's cost, the root's included, equals the cost formulas evaluated by hand over the final cardinalities of its subtree

### Requirement: Statistics coverage of a statement
The statistics snapshot collected for a statement SHALL cover every node table and relationship table its query graphs bind, including the inner relationship tables of a recursive relationship, whose outer internal ID names no table.

#### Scenario: Recursive relationship statistics
- **WHEN** statistics are collected for a statement whose only relationship is the recursive pattern `knows*1..2`
- **THEN** the snapshot contains the `knows` relationship statistics, read once per stored direction

### Requirement: Intersection candidates
Cost-based enumeration SHALL plan each exact level's intersections before its inner joins. An intersection whose build rooted at its bound node is not retained for the one-relationship subgraph SHALL plan that build, when the relationship's scan directions allow it. An intersection SHALL list its builds, each with its key, ordered by the key's variable name and then by the build's join encoding, not by the order the query writes its patterns in.

#### Scenario: Intersection builds do not follow pattern order
- **WHEN** benchmark query q30 is optimized with the statistics of a seeded graph, once as written and once with the comma-separated patterns of its first `MATCH` reversed
- **THEN** both plans have the same join encoding and return the same rows

#### Scenario: A directed triangle closes through an intersection
- **WHEN** the directed triangle `(a)-[:knows]->(b)-[:knows]->(c)-[:knows]->(a)` is enumerated with a cost model and fixture statistics, where each one-relationship subgraph retains one scan direction
- **THEN** at least one complete plan closes the triangle through an intersection, whose builds start at the intersection's bound nodes

#### Scenario: A wide cycle keeps its intersections when its levels fill
- **WHEN** the recorded LSQB q3 shape is enumerated with a cost model and fixture statistics, and its exact levels reach the subgraph limit
- **THEN** at least one complete plan holds an intersection
