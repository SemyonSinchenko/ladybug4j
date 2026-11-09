# Spec Delta

## ADDED Requirements

### Requirement: Correlated subquery unnest solver
The `CorrelatedSubqueryUnnestSolver` pass SHALL run at its native position, as native does. For each hash join whose probe child is an accumulate, it SHALL set the dependency to `BUILD_DEPENDS_ON_PROBE` and the direction to `PROBE_TO_BUILD`. It SHALL link every expressions scan in the build side to that accumulate, then solve the accumulate's child with the enclosing accumulate. An expressions scan left without an accumulate SHALL fail as a planner invariant violation.

#### Scenario: Correlated optional leg is linked
- **WHEN** `MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID` is optimized
- **THEN** the left join carries `BUILD_DEPENDS_ON_PROBE` and `PROBE_TO_BUILD`, its build side's expressions scan reads the probe side's accumulate, and the trace reports the pass as implemented

#### Scenario: Chained correlated legs
- **WHEN** two chained correlated optional legs are optimized
- **THEN** each expressions scan is linked to the accumulate of its own join, never to the other's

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

## MODIFIED Requirements

### Requirement: Placeholder passes are disclosed
A native pass not yet implemented SHALL be present in the sequence as a placeholder that returns its input unchanged. The optimizer support output SHALL list each placeholder by its native name. A placeholder MUST NOT be reported as implemented, and it MUST be used only where skipping the pass preserves query results.

#### Scenario: Placeholders listed
- **WHEN** the optimizer support entries are read
- **THEN** each native pass has exactly one entry, marked implemented, partial, or placeholder, matching the status the pass reports in the trace, where a partial entry lists its placeholder sub-rules, the placeholder entries include the unwind, foreign-join, order-by pushdown, and aggregate-key dependency passes, and the group-key predicate and correlated-subquery passes are implemented

#### Scenario: Placeholder preserves results
- **WHEN** a benchmark plan is optimized with every placeholder pass
- **THEN** the interpreter returns the reference result

### Requirement: Semi-mask SIP selection
For each hash join not marked `PROHIBIT` whose probe child is not an accumulate, the optimizer SHALL apply native build-to-probe SIP to an inner join when the build side has a filter or index scan or the probe cardinality exceeds `SIP_RATIO` times the build's. Otherwise, unless marked `PROHIBIT_PROBE_TO_BUILD`, it SHALL apply probe-to-build SIP to an inner or left join when native probe qualification holds and the probe is the smaller side. A left join SHALL never get build-to-probe SIP. An intersection marked `PROHIBIT_PROBE_TO_BUILD` SHALL get `v0.22.1` build-to-probe maskers on its probe side's node scans.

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
- **WHEN** a correlated expressions-scan optional leg is optimized
- **THEN** the SIP pass adds no semi masker for its join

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
