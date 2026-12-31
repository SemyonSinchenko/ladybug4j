## MODIFIED Requirements

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take exactly these primitive arguments, the current session-exposed options: memory budget in bytes; worker count, 0 meaning the engine default; codegen mode name, one of `INTERPRETED` and `ADAPTIVE`; names of built-in optimizer rules to switch on; names of built-in optimizer rules to switch off, empty keeping the rules on by default; work directory, empty meaning none (spilling off), with stage profiles off either way; spill quota in bytes, 0 meaning none; whether the database shares the process budget. Every other engine option SHALL keep its default. The process budget is one shared budget ("Shared process budget" of common/memory) per JVM for the sessions opened with sharing: the first such open sizes it at its memory budget, and a later sharing open with another memory budget SHALL fail with `LBJ-client-invalid-argument` before any file is opened.

#### Scenario: Options are applied
- **WHEN** a session is opened with a budget of 256 MiB, 2 workers, and mode `INTERPRETED`, and another with a worker count of 0
- **THEN** the first database's memory status reports a budget of 268,435,456 bytes, its queries run with 2 workers, and no stage is compiled; the second's queries run with the engine's default worker count

#### Scenario: Codegen modes
- **WHEN** sessions are opened with mode `ADAPTIVE`, and with the modes `EAGER`, `TIERED` and `VERIFY`
- **THEN** the first database runs in the engine's adaptive codegen mode, and the others fail with `LBJ-client-invalid-argument` naming `INTERPRETED, ADAPTIVE`

#### Scenario: Spill options are applied
- **WHEN** a session is opened with a work directory that does not exist yet and a quota of 1 GiB, and another with an empty work directory
- **THEN** the first database's memory status reports the work directory's `spill` subdirectory, which exists, and a quota of 1,073,741,824 bytes, and the second reports spilling off

#### Scenario: Sessions share the process budget
- **WHEN** two sessions are opened with sharing and a budget of 512 MiB, a third with sharing and 256 MiB, and a fourth without sharing
- **THEN** the first two report a shared budget of 536,870,912 bytes with both as members, the third fails with `LBJ-client-invalid-argument` naming the process budget's size, and the fourth reports no shared budget

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, a mode name other than the five accepted names, an unknown or repeated rule name in either list, a rule both switched on and off, a work directory that names an existing regular file or cannot be created, or a negative spill quota SHALL fail with `LBJ-client-invalid-argument` before any database file is opened.

#### Scenario: Invalid open options
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one, with mode `eager` in lower case or `FAST`, with a work directory that names a regular file, or with a quota of -1
- **THEN** opening fails with `LBJ-client-invalid-argument`, its message stating the minimum, listing the accepted names, or naming the option, and no database file is opened

### Requirement: Public Java API
The module `io.github.semyonsinchenko.ladybug4j.main` SHALL export exactly one package unqualified, `io.github.semyonsinchenko.ladybug4j.api`, holding the user API: `Database` (open with a path or a location and options, connect, the admission counters as `Database.AdmissionStatus`, a value class without a public constructor, close), `DatabaseOptions` (string keys and values plus named memory-budget, thread and work-directory settings, and the plugin objects it registers: optimizer rules, result formats, storage providers, byte sources, function libraries and table functions, and the shared memory budget it draws from; each is read back by a public getter, `settings`, `optimizerRules`, `resultFormats`, `storageProviders`, `byteSources`, `functionLibraries` and `tableFunctions`, which the engine's open path reads too), `SharedMemoryBudget` (a budget several databases share, created with its size, reporting its size, used bytes and open databases), `Connection` (time zone, result format, prepare, query, execute, interrupt, close), `PreparedStatement` (query text, explain), `QueryResult` (column count, names and Cypher type names, one export into a caller-allocated Arrow C stream (`exportArrowStream`, which the optional Arrow adapter wraps as a reader) or the units of its result format (`nextUnit`), a non-blocking end probe, cancel, close), `QueryParameters` (the typed values of "Java connection parameters"), `ClientException` (with public constructors from a code and a message, optionally a cause code or a span, which the engine's error mapping uses) and `ClientErrorCodes`. Java has no access level between package and public inside one module, so these getters and constructors stay public rather than behind a shared-secrets accessor. No public signature of the package SHALL name an engine type other than an extension interface of an `spi` package; the API names no other non-JDK type. Every API method SHALL throw only `ClientException`, mapped as "Only client errors cross the boundary" maps session failures, and options SHALL be validated by the same code and with the same messages as "Open options are validated first". The engine types (`main.Database`, `main.Connection`, `main.QueryResult` and the rest of package `main`) SHALL be exported only to `benchmark`; tests reach them from the class path.

#### Scenario: Rows through an Arrow reader
- **WHEN** a statement with a string parameter is prepared through the API, executed, and its result handed to an Arrow reader
- **THEN** the reader yields the hand-checked rows, a second reader request fails with `LBJ-client-invalid-state`, and an execution with other values overrides the prepared default for that run

#### Scenario: Failures carry codes
- **WHEN** a malformed query, an unknown label, an unknown time zone, an out-of-range `INT8` value, an unknown option key or a non-numeric thread count is given, or a missing directory is opened
- **THEN** the API throws `ClientException` with `LBJ-client-parser` (with the span), `LBJ-client-binder`, `LBJ-client-invalid-argument` for the next four, and `LBJ-client-open`

#### Scenario: A closed result is not readable
- **WHEN** a result is closed and then handed to an Arrow reader
- **THEN** the call fails with `LBJ-client-invalid-state`
