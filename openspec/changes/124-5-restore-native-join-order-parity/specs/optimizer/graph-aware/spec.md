# Spec Delta

## ADDED Requirements

### Requirement: Native join order on recorded workload shapes
For every query shape recorded in the optimizer fixture manifest with a native plan, the optimizer SHALL choose the same join order and hash-join build sides as native `v0.22.1` under the same statistics, except where the two plans have exactly equal cost and native's plan is among the enumerated plans at that cost. The manifest SHALL record LSQB q3, LSQB q6, and temporal `b02_fan_in_window_ctl` shapes.

#### Scenario: Triangle with location
- **WHEN** an LSQB q3-shaped query (three persons in a `knows` triangle, each located in a city of the same country) is optimized with fixed statistics in which the two-hop `knows` estimate exceeds the city-pair estimate
- **THEN** the plan joins the persons through their shared country before closing the triangle, as native does, and no hash-join build holds every two-hop `knows` path

#### Scenario: Interest hop after the join
- **WHEN** an LSQB q6-shaped query is optimized with fixed statistics
- **THEN** the plan builds a hash table on the two-person side and reads the interest relationship once per third person, as native does

#### Scenario: Endpoint property without a pattern build
- **WHEN** a `b02`-shaped fan-in query that projects a property of the middle node is optimized
- **THEN** the plan starts from a scan of the middle node with that property, as native does, and does not build the whole pattern keyed by the middle node's ID
