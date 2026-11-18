# Spec Delta

## ADDED Requirements

### Requirement: Checkpoint ratios against native from one session
Every Ladybug4j / native ratio a checkpoint report states SHALL divide a Ladybug4j cell by the native cell of the same query, dataset, worker count and session, run interleaved on the same host. A ratio computed against another session's cells SHALL be labelled context.

#### Scenario: Host drift between sessions
- **WHEN** native's times differ by more than the noise rule between this session and the previous one
- **THEN** every ratio in the report's thesis tables still comes from this session's native and Ladybug4j cells

#### Scenario: Native cell missing
- **WHEN** a query's native cell failed or was dropped in the session
- **THEN** the report lists no ratio for that query in its thesis tables and names the query as unpaired

### Requirement: Diagnostic index of a checkpoint session
A checkpoint session SHALL write a diagnostic index listing every profiled fork's recording, profile and log by query, engine, mode, worker count and kind, and SHALL record why a planned kind is absent. Profiled forks SHALL NOT be timing cells.

#### Scenario: Profiler unavailable
- **WHEN** `perf` or `hsdis` is missing or the instance exposes no hardware counters
- **THEN** the index records the kind as absent with the reason, and the session continues

#### Scenario: Recorded fork excluded from timing
- **WHEN** a fork runs with a profiler agent or a compilation log
- **THEN** its timings appear in no timing table of the report

### Requirement: Measured window per fork
The Java runner SHALL record per fork the wall-clock start and end of its measured executions, in milliseconds since the epoch, taken outside every timed execution; the native runner SHALL record it as null.

#### Scenario: Window recorded
- **WHEN** a query runs in one mode with one fork
- **THEN** its result holds one measured window whose end is not before its start
