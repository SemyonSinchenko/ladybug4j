# Spec Delta

## ADDED Requirements

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take, as primitive arguments, the database's memory budget in bytes, its worker count, where 0 means the engine default, and its codegen mode name, one of `INTERPRETED`, `EAGER`, `TIERED`, and `VERIFY`, where `VERIFY` is eager compilation with scalar verification. Every other engine option SHALL keep its default.

#### Scenario: Options are applied
- **WHEN** a session is opened with a budget of 256 MiB, 2 workers, and mode `INTERPRETED`
- **THEN** the database's memory status reports a budget of 268,435,456 bytes, its queries run with 2 workers, and no stage is compiled

#### Scenario: Default worker count
- **WHEN** a session is opened with a worker count of 0
- **THEN** its queries run with the engine's default worker count

#### Scenario: Verify mode
- **WHEN** a session is opened with mode `VERIFY`
- **THEN** its database compiles eagerly and verifies every compiled batch against the scalar evaluators

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, or a mode name other than the four accepted names SHALL fail with the invalid-argument client error before any database file is opened.

#### Scenario: Budget below the minimum
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one
- **THEN** opening fails with the invalid-argument client error stating the minimum, and no database file is opened

#### Scenario: Unknown mode
- **WHEN** a session is opened with mode `eager` in lower case, or `FAST`
- **THEN** opening fails with the invalid-argument client error listing the accepted names

### Requirement: Client limits are published
The minimum memory budget and the default budget's percentage of physical memory SHALL be readable from the distributable jar as a resource before any JVM starts, and SHALL equal `Limits.MIN_MEMORY_BUDGET_BYTES` and `Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL`.

#### Scenario: Resource matches the contract
- **WHEN** the client-limits resource is read from the built jar and compared with `Limits`
- **THEN** it states a minimum budget of 67,108,864 bytes and a default of 80 percent, each equal to its constant

## MODIFIED Requirements

### Requirement: Session open and ownership
A client session SHALL be opened either from a database path with engine options, in which case it owns the database it opens, or over an already open database, which it borrows. Closing a session SHALL close an owned database after the session's results, and SHALL leave a borrowed database open.

#### Scenario: Owned database closes with the session
- **WHEN** a session opened from a path is closed
- **THEN** its database is closed after every result of the session was closed

#### Scenario: Borrowed database stays open
- **WHEN** a session opened over an open database is closed
- **THEN** the database stays open and accepts new connections and sessions

#### Scenario: Open failure is a client error
- **WHEN** a session is opened from a path that has a pending WAL artifact or is not a supported database
- **THEN** opening fails with a client error carrying a stable code, and no session or database stays open
