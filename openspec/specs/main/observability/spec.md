# main/observability Specification

## Purpose
Defines the JFR events the engine emits so that query time can be attributed to prepare phases, code generation, pipelines, workers, morsels and operators, and the rule that these events cost nothing on hot paths while no recording enables them.

## Requirements

### Requirement: Prepare phase events
Every statement preparation SHALL emit one JFR event per prepare phase (parse, bind, statistics, plan, optimize, physical mapping, and code generation preparation) with its duration and a statement ID. A preparation whose plan comes from the plan cache SHALL emit only its parse and statistics events. A failed phase SHALL be marked failed, and no later phase or query event SHALL exist for that statement.

#### Scenario: Prepare phases are attributed
- **WHEN** a query is prepared and executed once while a recording with Ladybug4j events is active
- **THEN** the recording holds exactly one event for each of the seven prepare phases with the same statement ID, and one query event whose statement ID matches them

#### Scenario: Cached preparation
- **WHEN** a query is prepared twice on one database while a recording is active
- **THEN** the second preparation's statement ID has exactly one parse and one statistics event and no other phase event

#### Scenario: Failed preparation
- **WHEN** binding fails for a query while a recording is active
- **THEN** the recording holds the parse and bind phase events, the bind event is marked failed, and no later phase or query event exists for that statement

### Requirement: Query and code generation events
Every execution SHALL emit one query event with an execution ID, the statement ID, the worker count, the result row count, copied bytes per copy reason, the calling thread's CPU time for the execution, and the time that thread waited for results from the workers. Every region compilation request SHALL emit one event with the region, the cache outcome (hit, miss, or timeout), generated or interpreted with its fallback reason, and the render and compile times.

#### Scenario: Row count matches
- **WHEN** a query is executed once while a recording is active
- **THEN** its query event's row count equals the result's row count

#### Scenario: Cache miss then hit
- **WHEN** the same query is prepared twice in eager mode on one database with the plan cache off while a recording is active
- **THEN** each eligible region has a miss event for the first preparation and a hit event for the second, and only the miss events report a nonzero compile time

### Requirement: Pipeline, worker, and morsel events
Execution SHALL emit one JFR event per pipeline task, one per worker run of that task, and one per morsel a source claims, each carrying the execution ID. Morsel events SHALL carry the source's output rows, rows reaching the sink, bytes decoded, pages pinned, and copied bytes per copy reason, from worker-local counters; per-operator counters SHALL be emitted once per morsel and operator. No Ladybug4j event SHALL be emitted per row or per batch.

#### Scenario: Morsel events match the profile
- **WHEN** a scan–extend–result plan executes with several workers while a recording is active
- **THEN** the number of morsel events equals the profile's morsel count for the source, and the per-operator output rows summed over morsel events equal the profile's output rows of each operator

#### Scenario: Morsel events of an early stop
- **WHEN** a plan whose workers stop before their source is exhausted, a distinct capped by a limit or a streaming pipeline below a `LIMIT`, executes with one and with several workers while a recording is active
- **THEN** each worker's last claimed morsel has its morsel event and its per-operator events, and the morsel events still match the profile as in "Morsel events match the profile"

#### Scenario: Event granularity and correlation
- **WHEN** two queries execute one after the other while a recording is active
- **THEN** the event count is bounded by queries, phases, regions, pipelines, workers, and morsels times operators, and every pipeline, worker, morsel, and operator event carries the execution ID of the query that produced it

### Requirement: Worker timings
Worker events SHALL carry the time the worker's job waited between submission and start, and the time from the worker's start to its first morsel. These timings and the query event's CPU and result-wait times SHALL be taken only while the events are enabled.

#### Scenario: Worker and query timings bracket the execution
- **WHEN** a two-pipeline plan executes with several workers while a recording is active
- **THEN** every worker event has a non-negative queue wait and setup time, each worker's start minus its queue wait is not before its pipeline task's start, and the query event's result wait is at most its duration

#### Scenario: Timings cost nothing while disabled
- **WHEN** the steady-state and per-execution allocation-budget tests run without a recording
- **THEN** they pass unchanged, and no thread CPU time is read for the timing fields

### Requirement: Disabled events cost nothing on hot paths
When no recording enables the Ladybug4j events, execution SHALL allocate nothing per morsel or per batch for them and SHALL NOT touch shared state per morsel for them. Counters feeding events SHALL be worker-local primitives. A recording started while no query runs SHALL record every event of the queries that follow. Without the `jdk.jfr` module no event SHALL be created, and no event class loaded, on any path.

#### Scenario: No allocation without recording
- **WHEN** the worker's morsel-start and morsel-end bookkeeping runs repeatedly, and the same plan executes over 50 and over 450 batches on one worker, without an active recording under the steady-state allocation measurement
- **THEN** zero bytes are allocated per morsel and per additional batch

#### Scenario: Recording enabled mid-session
- **WHEN** a recording starts while no query runs, and a query then executes
- **THEN** that query's events are all recorded
