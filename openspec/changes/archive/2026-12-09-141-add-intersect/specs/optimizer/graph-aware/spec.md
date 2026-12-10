## MODIFIED Requirements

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

## REMOVED Requirements

### Requirement: Native join-order transitions
**Reason**: Its exception for intersections ends now that the processor executes them (change 141), and OpenSpec refuses a MODIFIED block that drops the exception's scenario.
**Migration**: Replaced by "Native join-order transitions with intersections".

## ADDED Requirements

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
