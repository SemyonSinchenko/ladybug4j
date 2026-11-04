# Spec Delta

## MODIFIED Requirements

### Requirement: Nested in-memory test sources
Test-only in-memory sources SHALL construct nested columns using complete parameterized types and freeze input objects into primitive buffers and child metadata before scanning. Nested test scans SHALL use the production vector hierarchy and shared copy operations without allocating objects per value.

#### Scenario: Builder input is detached
- **WHEN** a nested test column is built, its caller-owned input collections are mutated, and it is scanned repeatedly
- **THEN** the original frozen values are returned with independent parent selection and the steady-state scan allocation budget holds

#### Scenario: List query support uses the same vectors
- **WHEN** a query-admitted LIST or ARRAY property from an in-memory or native catalog is projected
- **THEN** it evaluates through the same production nested vectors and returns the declared values

#### Scenario: Query support remains deferred
- **WHEN** a STRUCT, MAP, UNION or graph-valued property is projected
- **THEN** the existing binder unsupported-type diagnostic still occurs before execution
