# Spec Delta

## ADDED Requirements

### Requirement: Timestamp types in generated stages
Generated stages SHALL compute timestamp values in `long` slots and `DATE` values in `int` slots, and SHALL inline the unit-conversion definitions of their casts. The logical type, and so the unit, SHALL be part of the stage cache key. A timestamp constant SHALL be held in a typed constant slot.

#### Scenario: Mixed-unit filter
- **WHEN** `MATCH (n:T) WHERE n.d < n.ts AND n.ns >= n.ts RETURN CAST(n.ns AS DATE)` is run in eager mode with `d` a `DATE`, `ts` a `TIMESTAMP` and `ns` a `TIMESTAMP_NS`
- **THEN** the filter and projection run generated over native's common types, with the casts of `d` and `ns` inlined, and results and errors equal the scalar evaluators'

#### Scenario: Units separate cache keys
- **WHEN** the same expression shape is compiled over `TIMESTAMP_MS` and over `TIMESTAMP_SEC` columns
- **THEN** the two regions have different stage cache keys

#### Scenario: Timestamp constants
- **WHEN** a region comparing a column with `timestamp('2024-06-01 00:00:00')` and with a `TIMESTAMP_TZ` parameter is compiled
- **THEN** the constant slots hold the stored values, and the generated source contains no value text of either constant
