## MODIFIED Requirements

### Requirement: Semi-mask SIP selection
For each hash join not marked `PROHIBIT` whose probe child is not an accumulate, the optimizer SHALL apply build-to-probe SIP to an inner join when the build side has a filter or index scan or the probe cardinality exceeds the SIP ratio times the build's; otherwise, unless `PROHIBIT_PROBE_TO_BUILD`, probe-to-build SIP (also over a probe side holding a recursive extend) to an inner, left, mark or count join when probe qualification holds and the probe is the smaller side. Probe qualification SHALL hold when the probe child is not an accumulate and holds a filter, an index scan, an extension or a constant limit, or is a node scan.

#### Scenario: Filtered build masks the probe
- **WHEN** a query whose hash-join build sides filter on names is optimized with fixture statistics
- **THEN** each such join has build-to-probe SIP with a semi masker keyed on the join node, targeting scans of that node on the probe side

#### Scenario: SIP reduces work
- **WHEN** plans with SIP and the same plans without SIP run on seeded graphs where the build side filters keys
- **THEN** both return the reference result, and the SIP plans produce strictly fewer probe-scan rows or expanded edges

#### Scenario: Prohibited join
- **WHEN** a hash join is marked `PROHIBIT`
- **THEN** no semi masker is added for it and the trace names the prohibition

#### Scenario: Left, mark and count joins
- **WHEN** unnested optional legs and `EXISTS` subqueries whose build sides filter, and unnested optional legs, `EXISTS` and `COUNT` subqueries whose probe sides are smaller, are optimized with statistics
- **THEN** the first get no probe-side masker, the second get probe-to-build SIP, and every result equals the plan without SIP for 1 and 3 workers

#### Scenario: Correlated leg keeps the solver's SIP
- **WHEN** a correlated expressions-scan optional leg or subquery is optimized
- **THEN** the SIP pass adds no semi masker for its join

#### Scenario: Probe-to-build over a recursive extend
- **WHEN** a recursive pattern's join qualifies for probe-to-build SIP and not for build-to-probe SIP, with and without a tracked path
- **THEN** the probe side's accumulate holds the recursive extend, a semi masker below it masks the build side's scan, and the results equal those of the plan without SIP for 1 and 4 workers in every execution tier

#### Scenario: A top-k probe masks a recursive build
- **WHEN** a bare `ORDER BY … LIMIT 2` over a node scan is the probe side of a join whose build side holds a recursive extend from that node
- **THEN** the join takes probe-to-build SIP with a `RECURSIVE_EXTEND_INPUT_NODE` masker, and the results equal those of the plan without SIP for 1 and 4 workers in every execution tier
