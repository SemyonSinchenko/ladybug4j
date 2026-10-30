# Spec Delta

## ADDED Requirements

### Requirement: Process memory limit is split by the package
A start SHALL derive all memory sizing from one process memory limit, by default 80 % of the container-aware physical memory. The heap SHALL be a quarter of the limit, at least 256 MiB and at most 8 GiB; 128 MiB SHALL be reserved for JVM overhead; the rest SHALL be the data budget. The JVM SHALL start with `-Xmx` set to the heap and `-XX:MaxDirectMemorySize` set to the data budget.

#### Scenario: Split of 4 GiB
- **WHEN** the JVM is started with a process memory limit of 4 GiB
- **THEN** its input arguments contain `-Xmx1073741824` and `-XX:MaxDirectMemorySize=3087007744`, and a database opened in that process has a memory budget of 3,087,007,744 bytes (4,096 − 1,024 − 128 MiB)

#### Scenario: Heap bounds
- **WHEN** the JVM is started with a process memory limit of 512 MiB, and in another process with 64 GiB
- **THEN** the heap is 256 MiB in the first and 8 GiB in the second

#### Scenario: Default limit
- **WHEN** a database is opened without an explicit start
- **THEN** the process memory limit is 80 % of the container-aware physical memory and the split above applies to it

### Requirement: Memory limit is validated before the JVM starts
A process memory limit larger than the container-aware physical memory, or whose data budget is below the minimum budget published in the jar, SHALL fail with `LBJ-python-invalid-argument` before the JVM starts. The minimum SHALL be read from the jar without starting a JVM.

#### Scenario: Limit too small
- **WHEN** a start requests a process memory limit whose data budget is below the published minimum
- **THEN** the start fails with `LBJ-python-invalid-argument` stating the smallest accepted limit, and no JVM starts

#### Scenario: Limit above physical memory
- **WHEN** a start requests a process memory limit larger than the container-aware physical memory
- **THEN** the start fails with `LBJ-python-invalid-argument` stating the requested and the available bytes, and no JVM starts

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads` and `codegen`. `threads` SHALL be a positive worker count, by default the engine default. `codegen` SHALL be one of `interpreted`, `eager`, `tiered`, and `verify`, by default `eager`, where `verify` is eager compilation with scalar verification. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** a database is opened with `threads=2` and `codegen="interpreted"`
- **THEN** its queries run with two workers and without compiled stages

#### Scenario: Invalid codegen mode
- **WHEN** a database is opened with `codegen="fast"`
- **THEN** opening fails with `LBJ-python-invalid-argument` listing the accepted modes, and no session is opened

## MODIFIED Requirements

### Requirement: Start configuration is fixed for the process
A start SHALL be described by its configuration: log directory, log level, process memory limit, and extra JVM options. A later start, explicit or implicit, with an equal configuration SHALL do nothing. A start with a different configuration, or any start after a JVM was started in the process by other code, SHALL fail and leave the running JVM unchanged.

#### Scenario: Start twice with the same configuration
- **WHEN** the JVM is started and then started again with the same configuration
- **THEN** the second call returns without error and the JVM is unchanged

#### Scenario: Start twice with different flags
- **WHEN** the JVM is started and then started again with different extra JVM options, log level, or process memory limit
- **THEN** the second call fails with `LBJ-python-jvm-already-started`, its message lists the running and the requested configuration, and the running JVM is unchanged

#### Scenario: JVM started by other code
- **WHEN** a JVM was started in the process through JPype by other code and the package is then asked to start
- **THEN** the call fails with `LBJ-python-jvm-foreign`

#### Scenario: Extra option that sets the class path
- **WHEN** a start requests an extra JVM option that sets the class path or one of the options the package manages itself
- **THEN** the start fails with `LBJ-python-invalid-argument` naming the option, and no JVM starts

#### Scenario: Extra option that sizes memory
- **WHEN** a start requests an extra JVM option that sets the heap size, the direct memory size, or the JVM's physical memory assumptions, such as `-Xmx2g`, `-Xms1g`, `-XX:MaxDirectMemorySize=1g`, or `-XX:MaxRAMPercentage=50`
- **THEN** the start fails with `LBJ-python-invalid-argument` naming the option and pointing to the process memory limit, and no JVM starts

### Requirement: Upstream-shaped public API
The package SHALL offer `Database(path, *, threads=None, codegen=None)`, `Connection(database)`, `Connection.execute(query, parameters=None)` returning a `QueryResult`, and on `QueryResult` the methods `get_column_names()`, `get_as_arrow(chunk_size=None)`, `get_as_df()`, `get_as_pl()`, and `close()`. `Database`, `Connection`, and `QueryResult` SHALL be context managers whose exit closes them, and close SHALL be idempotent.

#### Scenario: Query to Arrow
- **WHEN** a supported query is executed on a committed fixture database and read with `get_as_arrow()`
- **THEN** the returned `pyarrow.Table` has the result's column names and types under the Arrow export mapping and the hand-checked rows

#### Scenario: Context managers close in order
- **WHEN** a database, a connection, and a result are opened in nested `with` blocks and the blocks exit
- **THEN** the result, connection, and database are closed, the session's `CLIENT_RESULTS` holders are gone, and a table read inside the blocks stays readable

#### Scenario: Parameters
- **WHEN** `execute` is called with a non-empty `parameters` mapping
- **THEN** it fails with the client-session parameter diagnostic `LBJ-main-client-parameters` and nothing is prepared, while `None` and an empty mapping run the query
