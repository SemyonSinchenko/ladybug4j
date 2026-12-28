## MODIFIED Requirements

### Requirement: Cardinality estimation
The default estimator SHALL follow the native `v0.22.1` estimator: node-domain scans, one-row primary-key scans, equality selectivity `1/NDV` or `0.01`, range selectivity under "Range selectivity", other predicates `0.1`, extension rates from degree statistics, node-ID hash-join and intersection formulas, flattening by group multiplier, and aggregate key domains. Planning estimates SHALL cap a constant `LIMIT k`, plain or top-k, at the smaller of its child's estimate and `k` (at least one); final-plan estimates SHALL be `k`. The planning cap departs from native, whose planning keeps the child's cardinality. Estimates SHALL be deterministic and saturate; the fixture manifest records every case that departs from native.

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
