# Spec Delta

## ADDED Requirements

### Requirement: Instructions per input row of grouping
For a cell of the typed `group` shape, the kit SHALL record the retired instructions of the measured executions per input row, for Ladybug4j and native on the same host, when the host exposes the instruction counter; otherwise it SHALL record the fact as absent with the reason.

#### Scenario: Counter available
- **WHEN** a `group` cell runs on a host whose `perf` exposes `instructions`
- **THEN** its result lists instructions per input row for both engines
