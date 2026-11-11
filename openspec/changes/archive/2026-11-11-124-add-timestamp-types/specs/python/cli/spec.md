# Spec Delta

## ADDED Requirements

### Requirement: Timestamp fields in graph value text
In the one-line native shell form of a node, relationship or path value, a field of a timestamp type SHALL be written as native `v0.22.1`'s value text: `YYYY-MM-DD HH:MM:SS`, a fraction only when the microseconds are non-zero with trailing zeros removed, the BC form for years before 1, and `+00` after a `TIMESTAMP_TZ` value. The text SHALL be computed from the exported integer value, so that every stored value prints, including years outside 1–9999 and nanoseconds.

#### Scenario: Node with timestamps as CSV
- **WHEN** `MATCH (n:T) RETURN n` is run with `--output csv` over a node whose `TIMESTAMP` field holds 2020-01-01 00:00:00.5 and whose `TIMESTAMP_TZ` field holds the epoch
- **THEN** the node text contains `2020-01-01 00:00:00.5` and `1970-01-01 00:00:00+00`, equal to native's `-m csv` output for the same row

#### Scenario: Values datetime cannot hold
- **WHEN** a node's `TIMESTAMP_NS` field holds 1500 and its `TIMESTAMP` field holds a value in the year 0
- **THEN** the node text contains `1970-01-01 00:00:00.000001` and `0001-01-01 (BC) 00:00:00`, as native prints them
