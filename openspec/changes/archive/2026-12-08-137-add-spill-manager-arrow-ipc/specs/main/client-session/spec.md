## MODIFIED Requirements

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take, as primitive arguments:
- the database's memory budget in bytes;
- its worker count, where 0 means the engine default;
- its codegen mode name, one of `INTERPRETED`, `EAGER`, `TIERED`, `ADAPTIVE`, and `VERIFY`, where `VERIFY` is eager compilation with scalar verification;
- the names of the built-in opt-in optimizer rules to switch on;
- the spill directory, where an empty string means spilling is off;
- the spill quota in bytes, where 0 means no quota.

Every other engine option SHALL keep its default.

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

#### Scenario: Spill options are applied
- **WHEN** a session is opened with a writable spill directory and a quota of 1 GiB, and another with an empty spill directory
- **THEN** the first database's memory status reports that directory and a quota of 1,073,741,824 bytes, and the second reports spilling off

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, a mode name other than the five accepted names, an unknown opt-in rule name, a spill directory that names an existing regular file or cannot be created, or a negative spill quota SHALL fail with the invalid-argument client error before any database file is opened.

#### Scenario: Budget below the minimum
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one
- **THEN** opening fails with the invalid-argument client error stating the minimum, and no database file is opened

#### Scenario: Unknown mode
- **WHEN** a session is opened with mode `eager` in lower case, or `FAST`
- **THEN** opening fails with the invalid-argument client error listing the accepted names

#### Scenario: Invalid spill options
- **WHEN** a session is opened with a spill directory that names a regular file, or with a quota of -1
- **THEN** opening fails with the invalid-argument client error naming the option, and no database file is opened

### Requirement: Memory status table
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, each current holder with its pool and bytes, the spill directory with the spill quota and the spill bytes on disk, and each running query's spillable, pinned, working and spilled bytes, and SHALL never block reservations or releases. A client result's holder SHALL report the chunk bytes of its result-stream region.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a streaming handle holds untaken batches
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with its region's chunk bytes, at least those batches' bytes

#### Scenario: Spill rows
- **WHEN** the memory status is requested on a database without a spill directory, and on one with a spill directory and a 1 GiB quota while a query runs
- **THEN** the first lists one `SPILL` row set named `off` with zero quota and bytes, and the second lists the directory with quota 1,073,741,824 and a `QUERY` row set for the running query
