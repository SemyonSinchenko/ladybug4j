# Spec Delta

## MODIFIED Requirements

### Requirement: Standard commands
The repository SHALL document and provide standard commands for: build,
unit/integration tests, repeated runs of one test class, formatting,
committed-fixture verification, opt-in native-oracle runs, launcher distribution,
JMH microbenchmarks, and single-query profiling. Changes that add an activity (for
example the Python package) add its standard command. Later changes and CI MUST use
these commands rather than ad-hoc scripts. No command run by `check` SHALL invoke a
native binary.

#### Scenario: Standard commands exist and are documented
- **WHEN** a contributor follows the repository documentation
- **THEN** each listed activity has exactly one standard command that runs successfully

#### Scenario: Measurement commands are the documented ones
- **WHEN** a contributor looks up how to run microbenchmarks or profile one query
- **THEN** the documentation names `./gradlew jmh -Ppreset=<preset>` and `./gradlew :benchmark:profileQuery` as the only standard measurement commands, and no per-module or ad-hoc benchmark command is documented beside them

#### Scenario: Measurement is not part of check
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it compiles every JMH source set but runs no JMH benchmark and no query profile

## ADDED Requirements

### Requirement: Repeated test runs
The build SHALL provide a per-module task that runs one selected test class, optionally one method of it, a given number of times. Each repetition SHALL run in a fresh JVM with the module's test classpath and JVM options, several repetitions SHALL run at the same time to load the machine, and each SHALL be bounded by a timeout. The task SHALL report every failed repetition and fail if any did. `check`, `build`, `test`, and `integrationTest` SHALL NOT depend on it.

#### Scenario: Every repetition is reported
- **WHEN** a test class that fails in 3 of 50 repetitions is run with a repeat count of 50
- **THEN** the task runs 50 repetitions in fresh JVMs, names the 3 failed repetitions with their first failure, and fails

#### Scenario: Missing or invalid selection
- **WHEN** the task is run without a test class, with a repeat count below 1, or with a class the module does not contain
- **THEN** it fails before starting any JVM with a message naming the expected properties

#### Scenario: Hung repetition
- **WHEN** a repetition does not finish within its timeout
- **THEN** that JVM is killed, the repetition is reported as timed out, and the remaining repetitions still run

#### Scenario: Not part of the gates
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it contains no repeated-run task

### Requirement: Stable concurrency and allocation tests
A test that checks cancellation, scheduling, memory budgets, eviction, or an allocation budget SHALL pass 50 consecutive repetitions of the repeated-run command under its parallel load. It SHALL force any thread interleaving it asserts on through a test hook or latch rather than wait for it by chance, and SHALL NOT assert an ordering the specification does not promise.

#### Scenario: Interleaving forced, not hoped for
- **WHEN** a test asserts that a specific race window was exercised
- **THEN** it reaches that window through a hook or latch on every run, not by polling for a chance interleaving

#### Scenario: Fixed flaky test
- **WHEN** a test that this change stabilized is run with a repeat count of 50
- **THEN** all 50 repetitions pass

### Requirement: Steady-state allocation measurement
An allocation-budget test SHALL measure steady state: it SHALL warm the measured code until its allocation per unit stops falling or a round meets the budget, measure several rounds, and assert on the smallest per-unit value. On failure it SHALL report every round's value. A budget SHALL NOT be raised to absorb warm-up or measurement noise.

#### Scenario: Warm-up allocation is not counted
- **WHEN** the measured code allocates only until it is compiled, and allocates nothing afterwards
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Steady allocation is caught
- **WHEN** the measured code allocates 32 bytes on every call after it is compiled
- **THEN** an allocation-budget test with a budget of 0 bytes fails and reports each round's per-call value

#### Scenario: Worker-thread allocation
- **WHEN** an allocation budget applies to work done on scheduler worker threads
- **THEN** the measurement counts those worker threads' allocation with the same warm-up and rounds
