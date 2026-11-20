## ADDED Requirements

### Requirement: Committed harness configuration
Every session-tunable constant of the measurement kit (runner defaults, warm-up and series sizes, JIT and load thresholds, JMH presets, the noise rule, idle states, checkpoint windows) SHALL have exactly one definition, in the committed file `benchmark/harness/harness-config.json`. The Java runner, the build-logic JMH presets and the Python kit SHALL read it and keep no literal copy; the benchmark jar and the build-logic plugin SHALL carry the same file.

#### Scenario: Every reader takes its values from the file
- **WHEN** the harness self-tests run in `check`
- **THEN** every key has its declared kind, every key a reader needs is present, the copies on the benchmark jar and plugin classpaths equal the committed file, and no reader source holds a literal copy of a configured value

#### Scenario: Missing key
- **WHEN** a reader loads a configuration that lacks a key it needs or holds it with the wrong kind
- **THEN** loading fails naming the key

## MODIFIED Requirements

### Requirement: Preset scope
The `smoke` and `full` presets SHALL use the forks, warmup and measurement iterations and times, and timeouts that the harness configuration sets for them. The `full` preset SHALL use at least three forks and longer warmup and measurement than `smoke`; it is maintainer-run. Both presets SHALL attach the JMH GC profiler, and each subproject's run SHALL carry a finite timeout.

#### Scenario: Smoke options
- **WHEN** a benchmark runs under the `smoke` preset
- **THEN** its JMH result records the forks, warmup iterations and measurement iterations the harness configuration sets for `smoke`, and GC profiler secondary metrics including allocation per operation

#### Scenario: Run exceeds its timeout
- **WHEN** a subproject's benchmark run exceeds the preset's timeout
- **THEN** the run is stopped and the command fails, naming the subproject

### Requirement: Grid JMH preset
The root `jmh` command SHALL accept a third fixed preset, `grid`, for parameter grids on a session instance, with the forks, iterations, times and finite timeout the harness configuration sets for it, and the JMH GC profiler. An unknown preset SHALL still fail naming `smoke`, `full`, and `grid`.

#### Scenario: Grid preset options
- **WHEN** `./gradlew jmh -Ppreset=grid` runs a benchmark
- **THEN** the run record lists the forks and iterations the harness configuration sets for `grid`, and the GC profiler

### Requirement: Warm-up until stable
After the cold execution, a fork SHALL warm up by repeating the prepared execution for at least the minimum warm-up time, then until the last window of runs has a relative spread `(max − min) / median` at most the configured bound and the JIT compiled for at most the configured quiet compilation time during the last configured quiet span or more of warm-up, or the maximum warm-up time is reached. The native runner, which has no JIT, and a JVM that does not expose its compilation time SHALL warm up on the spread alone. The result SHALL record the warm-up runs, time, whether it ended stable, and, when it did not, whether the spread, the compilation or both failed.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs has a relative spread within the bound after the minimum time and the JIT compiled for at most the quiet compilation time during the last quiet span
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Compilation still running
- **WHEN** a query's last window is within the spread bound but the JIT compiled for more than the quiet compilation time since the quiet span began less than one quiet span ago
- **THEN** warm-up continues

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound, or compilation keeps running, until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable with the condition that failed

#### Scenario: Overlapping compilations
- **WHEN** compilations of about half a second each overlap on one CPU, so that a whole second passes without one completing, while more are queued, under a quiet span of three seconds and a quiet compilation time of 30 ms
- **THEN** warm-up continues until three seconds pass with at most 30 ms of completed compilation

### Requirement: Execution series per fork
The Java runner SHALL record, per fork, the wall time of every warm-up and measured execution in order. A fork with more than twice the configured complete series length SHALL keep that many executions, the first configured length of them complete and a uniform sample of the rest, and the result document SHALL say that it sampled.

#### Scenario: Warm-up curve
- **WHEN** a query runs 300 warm-up and 30 measured executions in one fork
- **THEN** the result document lists 330 times in execution order, marked warm-up or measured

#### Scenario: Long series
- **WHEN** a fork runs 50,000 executions under a configured complete series length of 10,000
- **THEN** the document keeps 20,000 times, the first 10,000 complete, and records that the rest were sampled

### Requirement: Load latency percentiles
Load mode SHALL record per query the p50, p95, p99, and p99.9 latency, and the executions per second of every window of the configured load window length.

#### Scenario: Throughput windows
- **WHEN** a load measurement lasts 60 seconds under a configured load window of 10 seconds
- **THEN** the load document lists six windows with their executions per second, and each query's four percentiles

### Requirement: Load mode
With a client count `n`, the runner SHALL run, per execution mode, one fresh JVM that opens the database once and runs `n` client threads. Each client SHALL use its own connection, prepare every query once, and execute them in a per-client order derived from a fixed seed, draining every result. The runner SHALL measure for a fixed time after a warm-up time, then stop the clients within the configured load join timeout. A client count that is not a positive integer SHALL fail with code 2 before any JVM starts.

#### Scenario: Several clients
- **WHEN** a query file with two queries runs in load mode with 4 clients, 2 s of warm-up and 5 s of measurement
- **THEN** one JVM per mode runs, four connections execute concurrently, and the result holds every query's count of measured executions and its latency statistics

#### Scenario: Normal options apply
- **WHEN** a load run is started with a worker count, a memory budget, a CPU list, and a JVM option
- **THEN** the load JVM opens the database with that worker count and memory budget, runs on those CPUs, and has that JVM option

#### Scenario: Invalid client count
- **WHEN** the runner is asked for 0 clients
- **THEN** it exits with code 2 naming the client count, and no JVM starts

### Requirement: Fork timeout
Every fork SHALL carry a finite timeout, the configured default unless the run sets one. A fork that exceeds it SHALL be stopped, its query reported as `timeout` for that mode with the cold timings it completed, and the remaining forks SHALL still run.

#### Scenario: Slow query
- **WHEN** a fork's query does not finish before the fork timeout
- **THEN** the fork's JVM is stopped, the query is reported as `timeout` for that mode, the next fork starts, and the runner exits with code 1

### Requirement: Runner help describes its formats
The runner's `--help` SHALL describe the options with their defaults, which it takes from the harness configuration, the query file format with an example, and the fields of the result document. Tests SHALL pin that every documented option is accepted and that a result document has exactly the documented top-level fields.

#### Scenario: Help and parser agree
- **WHEN** the help text is compared with the options the runner accepts
- **THEN** every option the runner accepts appears in the help, and every option the help names is accepted

#### Scenario: Help and document agree
- **WHEN** a result document is written
- **THEN** its top-level fields and per-query fields are exactly the ones the help names

### Requirement: JIT facts per fork
The Java runner SHALL record per fork, from the fork's flight recording, the deoptimizations by method and reason, the compilation count of the most compiled methods, the compilation failures, and the methods compiled at the top tier more than the configured storm count as a recompilation storm. The native runner SHALL record these facts as null, and the checkpoint report SHALL list every storm by cell.

#### Scenario: Storm flagged
- **WHEN** a kernel method is recompiled at the top tier more than the configured storm count in one fork
- **THEN** the result document names it under the fork's recompilation storm and the report lists the cell

### Requirement: Slow-streak facts per fork
The runner SHALL record per fork the share of measured executions slower than the configured slow-execution factor times that fork's median and the longest run of consecutive such executions.

#### Scenario: Intermittent slow executions
- **WHEN** a fork's measured executions alternate between a fast time and a time three times as long, in streaks, under a configured factor of 1.5
- **THEN** the fork's slow share is above zero and its longest slow streak is the longest such streak

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its run-to-run spread and its session's stability verdict. A session SHALL be stable when every calibration median is within the configured median drift of the first and each calibration's spread is at most the configured spread; this is the noise rule that session calibration applies. Each gate SHALL state its own acceptance rule in its change's design, such as the per-fork medians it compares and the threshold a ratio must meet. A number that falls outside its gate's acceptance rule, or that a session which is not stable recorded, SHALL be labelled noisy. A number that no gate covers SHALL be labelled noisy when its own spread exceeds the configured spread. No decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session, under a configured spread of 5 %, and no gate covers the number
- **THEN** the report lists the number with its spread and the label noisy, and no decision rests on it

#### Scenario: Drifting session
- **WHEN** the last calibration's median is 6 % above the first's, under a configured median drift of 3 %
- **THEN** every number of the session is labelled noisy

#### Scenario: Gate states its own rule
- **WHEN** a gate's design accepts a ratio from per-fork medians when every fork stays within the gate's stated threshold, and one fork exceeds it
- **THEN** the report lists the gate's numbers with their spread and the session's stability verdict, and labels that ratio noisy

### Requirement: Fork spread in the checkpoint report
For every cell with two or more forks, the checkpoint report SHALL list per query the ratio of the slowest to the fastest fork median, SHALL flag queries above the configured fork-spread flag, and SHALL show the fork's recompilation storms next to them.

#### Scenario: Bimodal query
- **WHEN** one fork of a query measures 8 ms and the other 150 ms, under a configured flag of 1.3
- **THEN** the report flags the query with a spread of about 19 and lists any storm of either fork

### Requirement: Session idle-state record
A remote session SHALL disable the idle states the harness configuration names, SHALL record the CPU idle states (names and disable flags) at its start, before and after every phase, and at its end, SHALL restore the instance's initial idle states when it ends or stops, and SHALL label each cell with the idle states it ran under.

#### Scenario: Restored after a stop
- **WHEN** a session that disabled C1E and C6 is stopped by the operator
- **THEN** the next start of the kit restores the recorded initial states before any phase, and the record shows both changes

### Requirement: Checkpoint timing cells use the steady-state windows
Every timing cell of a checkpoint or re-baseline session, native and Ladybug4j alike, SHALL run with at least the configured checkpoint minimum warm-up, the compile-quiescent warm-up rule, at least the configured checkpoint measured runs and at least the configured checkpoint measurement time. The checkpoint report SHALL flag every ratio that uses a cell measured with shorter windows, and SHALL label a cross-session comparison with a session whose windows differ as context.

#### Scenario: Typed cell
- **WHEN** a re-baseline session runs a typed `medium` cell
- **THEN** both the native and the Ladybug4j cell warm up for at least the configured checkpoint minimum until compile-quiescent and measure at least the configured checkpoint runs and time

#### Scenario: Earlier session with short windows
- **WHEN** the report compares a ratio with a previous session whose typed cells warmed up for 2-5 s
- **THEN** the previous value is shown labelled context, and the comparison is not counted as a change

### Requirement: Disabled events cost nothing on hot paths
When no recording enables the Ladybug4j events, execution SHALL allocate nothing per morsel or per batch for them and SHALL NOT touch shared state per morsel for them. Counters feeding events SHALL be worker-local primitives.

#### Scenario: Morsel boundary hook allocates nothing without recording
- **WHEN** the worker's morsel-start and morsel-end bookkeeping runs repeatedly without an active recording, under the steady-state allocation measurement
- **THEN** it allocates zero bytes per morsel

#### Scenario: Per-batch allocation unchanged without recording
- **WHEN** the same plan executes over 50 and over 450 batches on one worker without an active recording
- **THEN** the worker's allocated bytes per additional batch are zero

#### Scenario: Recording enabled mid-session
- **WHEN** a recording starts while no query runs, and a query then executes
- **THEN** that query's events are all recorded

### Requirement: Full drain through the Arrow stream
Every execution, cold, warm-up and measured, SHALL export its result through the Arrow C Data stream, import it in the same JVM, read every batch to the end, and release every batch and the stream. Draining SHALL create no Java object per row or value.

#### Scenario: Result fully read
- **WHEN** a query returning several batches is executed by the runner
- **THEN** every batch is imported and released, the reported row count equals the query's row count, and no export stays live after the execution

#### Scenario: Drain allocation
- **WHEN** a drain over 50 and over 450 batches of `INT64` and `STRING` columns is measured under the steady-state allocation measurement
- **THEN** the allocated bytes per additional batch stay within a small constant that does not depend on the batch's row count

## REMOVED Requirements

### Requirement: Dataset build output is checkpointed and local
**Reason**: Neither `check` nor the harness self-tests verify it: it needs a real native dataset build. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Scripted remote measurement session
**Reason**: Neither `check` nor the harness self-tests verify it: restart and overrun happen only in a live remote session. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Instance facts and CPU placement
**Reason**: Neither `check` nor the harness self-tests verify it: the facts are recorded only on a remote instance. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Session noise calibration
**Reason**: Neither `check` nor the harness self-tests verify it: only a remote session runs the calibration. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Baseline trees in a session
**Reason**: Neither `check` nor the harness self-tests verify it: the commit and jar recording runs only in a remote session. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: LDBC execution benchmark parameters
**Reason**: Neither `check` nor the harness self-tests verify it: no test exercises the parameters. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Typed data without native divergences
**Reason**: Neither `check` nor the harness self-tests verify it: no test checks the generated data against native divergences. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Cut steps leave no process behind
**Reason**: Neither `check` nor the harness self-tests verify it: the session self-test that covers it is not part of `check`. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Per-fork medians in the result
**Reason**: Neither `check` nor the harness self-tests verify it: no test asserts the per-fork medians. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Diagnostic index of a checkpoint session
**Reason**: Neither `check` nor the harness self-tests verify it: the checkpoint index script is not run by `check`. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Instructions per bound node and per edge
**Reason**: Neither `check` nor the harness self-tests verify it: it needs hardware counters on a session host. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Instructions per input row of grouping
**Reason**: Neither `check` nor the harness self-tests verify it: it needs hardware counters on a session host. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.

### Requirement: Cut cells keep finished queries
**Reason**: Neither `check` nor the harness self-tests verify it: the salvage path runs only in a live remote session. The measurement kit keeps the behavior; its record stays in the archived designs of the changes that added it.
**Migration**: None.
