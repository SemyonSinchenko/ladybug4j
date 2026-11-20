## MODIFIED Requirements

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take, as primitive arguments, the database's memory budget in bytes, its worker count, where 0 means the engine default, and its codegen mode name, one of `INTERPRETED`, `EAGER`, `TIERED`, `ADAPTIVE`, and `VERIFY`, where `VERIFY` is eager compilation with scalar verification. Every other engine option SHALL keep its default.

#### Scenario: Options are applied
- **WHEN** a session is opened with a budget of 256 MiB, 2 workers, and mode `INTERPRETED`
- **THEN** the database's memory status reports a budget of 268,435,456 bytes, its queries run with 2 workers, and no stage is compiled

#### Scenario: Default worker count
- **WHEN** a session is opened with a worker count of 0
- **THEN** its queries run with the engine's default worker count

#### Scenario: Verify mode
- **WHEN** a session is opened with mode `VERIFY`
- **THEN** its database compiles eagerly and verifies every compiled batch against the scalar evaluators

#### Scenario: Adaptive mode
- **WHEN** a session is opened with mode `ADAPTIVE`
- **THEN** its database runs in the engine's adaptive codegen mode

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, or a mode name other than the five accepted names SHALL fail with the invalid-argument client error before any database file is opened.

#### Scenario: Budget below the minimum
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one
- **THEN** opening fails with the invalid-argument client error stating the minimum, and no database file is opened

#### Scenario: Unknown mode
- **WHEN** a session is opened with mode `eager` in lower case, or `FAST`
- **THEN** opening fails with the invalid-argument client error listing the accepted names
