# Spec Delta

## MODIFIED Requirements

### Requirement: Compilation modes
The database SHALL support interpreted, eager, and tiered compilation modes, and interpreted mode SHALL be the default. Interpreted mode SHALL never compile. Eager mode SHALL compile at prepare. Tiered mode SHALL run scalar until a prepared statement reaches an execution-count threshold, then compile. Eager, tiered, and verification modes SHALL stay selectable by explicit configuration.

#### Scenario: Interpreted mode
- **WHEN** a statement is prepared and executed in interpreted mode
- **THEN** no class is compiled and every region runs on the scalar evaluators

#### Scenario: Default mode
- **WHEN** a database is opened with default options, and a statement with an eligible filter region is prepared and executed
- **THEN** no class is compiled, the region's status and cache status are `NOT_COMPILED`, and the result equals the eager-mode result

#### Scenario: Explicit eager mode
- **WHEN** a database is opened with eager mode selected explicitly, and the same statement is prepared
- **THEN** the eligible region is compiled at prepare and runs generated

#### Scenario: Tiered threshold
- **WHEN** a statement with tiered threshold 2 is executed three times
- **THEN** the first two executions run scalar, the third runs generated, and all three results are equal

## ADDED Requirements

### Requirement: Generated-stage coverage freeze
The set of generated-stage coverage SHALL equal a pinned set: every combination of scalar operation, first-input physical type, and flatness whose node class is not `UNSUPPORTED`, plus the production source files that use the Vector API. Growing or shrinking either set SHALL fail the pin. This pin SHALL hold until the single-source kernel emitter replaces it with its own coverage rule.

#### Scenario: Pinned coverage
- **WHEN** the coverage pin test classifies every scalar operation over every physical type, flat and unflat, under a species policy that supports every lane type
- **THEN** the set of combinations not classified `UNSUPPORTED` equals the pinned set exactly

#### Scenario: Pinned Vector API users
- **WHEN** the coverage pin test lists the production source files that import the Vector API
- **THEN** the list equals the pinned list exactly

#### Scenario: Operation outside the pinned set
- **WHEN** a region whose predicate uses a scalar operation outside the pinned set is prepared in eager mode
- **THEN** the region runs on the scalar evaluators, the code generation report names the node and the fallback reason, the execution profile records the region as scalar, and the result equals interpreted mode
