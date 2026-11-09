# Spec Delta

## MODIFIED Requirements

### Requirement: Semi-mask SIP selection
For each hash join not marked `PROHIBIT` whose probe child is not an accumulate, the optimizer SHALL apply native build-to-probe SIP to an inner join when the build side has a filter or index scan or the probe cardinality exceeds `SIP_RATIO` times the build's. Otherwise, unless marked `PROHIBIT_PROBE_TO_BUILD`, it SHALL apply probe-to-build SIP to an inner, left, mark or count join when native probe qualification holds and the probe is the smaller side. Only an inner join SHALL get build-to-probe SIP. An intersection marked `PROHIBIT_PROBE_TO_BUILD` SHALL get `v0.22.1` build-to-probe maskers on its probe side's node scans.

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

### Requirement: Direct relationship count
The optimizer SHALL rewrite a keyless aggregate with one non-distinct `COUNT(*)` or count of the relationship ID, over an extension in one direction from a node scan with no properties, with no filter, into the native `COUNT_REL_TABLE` operator. The relationship must have one label. Degree, chain, anti-edge chain, and reachable count rewrites are placeholders.

#### Scenario: Direct count
- **WHEN** `MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)` is optimized
- **THEN** the plan root's input is a `COUNT_REL_TABLE` for `knows`, and the interpreter returns the edge count

#### Scenario: Filtered count is not rewritten
- **WHEN** the same statement has a filter on `a`
- **THEN** no `COUNT_REL_TABLE` is created

#### Scenario: Anti-edge chain stays a mark join
- **WHEN** an LSQB q9-shaped query, a two-hop chain with a negated closing edge, an internal-ID inequality and a further hop under `COUNT(*)`, is optimized
- **THEN** the plan keeps its mark join and `NOT` filter, and the trace reports that the anti-edge chain rewrite declined as a placeholder

## ADDED Requirements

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
