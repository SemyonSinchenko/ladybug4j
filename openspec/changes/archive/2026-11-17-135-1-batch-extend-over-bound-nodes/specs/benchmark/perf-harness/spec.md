# Spec Delta

## ADDED Requirements

### Requirement: Instructions per bound node and per edge
For a cell of the fan-out ladder or of the typed `extend` shape, the kit SHALL record the retired instructions of the measured executions per bound node and per traversed edge, for Ladybug4j and native on the same host, when the host exposes the instruction counter; otherwise it SHALL record the fact as absent with the reason.

#### Scenario: Counter available
- **WHEN** an extend cell runs on a host whose `perf` exposes `instructions`
- **THEN** its result lists instructions per bound node and per edge for both engines

#### Scenario: Counter absent
- **WHEN** the host does not expose the instruction counter
- **THEN** the cell records the fact as absent with the reason and its timings remain valid
