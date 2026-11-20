## ADDED Requirements

### Requirement: Forced interleavings in concurrency and allocation tests
A test that checks cancellation, scheduling, memory budgets, eviction, or an allocation budget SHALL pass 50 consecutive repetitions of the repeated-run command under its parallel load. It SHALL force any interleaving it asserts on through a test hook or latch, SHALL NOT assert an ordering the specification does not promise, and SHALL accept every outcome the specification allows for a race.

#### Scenario: Interleaving forced, not hoped for
- **WHEN** a test asserts that a specific race window was exercised
- **THEN** it reaches that window through a hook or latch on every run, not by polling for a chance interleaving

#### Scenario: Outcome set
- **WHEN** a race may end in either of two outcomes the specification allows
- **THEN** the test accepts both, and each test that asserts one specific outcome forces it through a hook or latch

#### Scenario: Repeated under load
- **WHEN** a concurrency, memory-budget, eviction, or allocation test is run with a repeat count of 50 while the machine runs a full parallel `check`
- **THEN** all 50 repetitions pass

### Requirement: Allocation tests run serially after the module tests
Every test that asserts an allocation budget SHALL carry the JUnit tag `allocation`. Each module's `test` task SHALL exclude that tag. A dedicated `allocationTest` task of each module SHALL run the tagged tests with the classpath, JVM arguments, system properties and inputs of the module's `test` task, after that `test` task, and one test JVM at a time across the whole build. `check` SHALL depend on every `allocationTest` task, and the `Makefile` SHALL provide `make allocation-test`.

#### Scenario: Excluded from the module tests
- **WHEN** a module's `test` task runs
- **THEN** it runs no test tagged `allocation`

#### Scenario: Serial after the module tests
- **WHEN** `check` runs with parallel project execution
- **THEN** each `allocationTest` task starts after its module's `test` task, and no two `allocationTest` tasks run at the same time

#### Scenario: Part of the gate
- **WHEN** an allocation-budget test fails
- **THEN** `check` fails

### Requirement: Timeout tests on an injected clock
A test of a timeout SHALL drive the timeout through a clock injected into the code under test where that code can take one, and SHALL NOT assert that the timeout fired no earlier or no later than a wall-clock window.

#### Scenario: Timeout without a wall-clock window
- **WHEN** a test checks that a bounded wait gives up after its configured timeout
- **THEN** it advances the injected clock past the timeout and asserts the outcome, with no assertion on elapsed wall-clock time

### Requirement: Bounded test task timeouts
Every Gradle `Test` task SHALL carry a finite timeout: twenty minutes unless the module sets its own. A test task that exceeds it SHALL fail.

#### Scenario: Every test task is bounded
- **WHEN** the task graph of `check` is computed
- **THEN** every `Test` task in it has a finite timeout

### Requirement: Garbage-collection checks outside the gates
A test whose assertion needs the garbage collector to clear a reference SHALL carry the JUnit tag `gc` and SHALL run only in the module's `gcTest` task, which `check`, `build`, `test`, and `integrationTest` do not reach. The behavior it covers SHALL also have a structural test in `check` that asserts the reference is no longer held.

#### Scenario: Not part of the gates
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it contains no `gcTest` task and runs no test tagged `gc`

## MODIFIED Requirements

### Requirement: Permanent compatibility suite areas
The compatibility tier SHALL be bounded to a named permanent suite: format and
primitive serialization, WAL inspection, codecs, node columns, CSR, indexes,
catalog, a bounded end-to-end query set, a query execution oracle area, and a semantic oracle area. The query execution oracle area holds the native-captured result sets of `processor/pipeline-runtime`: the aggregate, distinct, order-by, recursive extend, path value, optional match, and subquery oracles; a new capture there SHALL cover a query shape whose native result is the open question, not a shape a self-contained test can state. The semantic
oracle area holds the tests that assert native-captured parser, binder, function,
expression, planner, or optimizer facts; a new native-captured assertion there SHALL
cover only a case where native behavior is the open question, such as error text,
null ordering, and overflow. A new test outside these areas that needs a database only
for input data SHALL use the in-memory test sources and read no native fixture.

#### Scenario: Suite membership is explicit
- **WHEN** a test class asserts native-captured expected values
- **THEN** it belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Operator oracles are a named area
- **WHEN** the aggregate, distinct, order-by, recursive extend, path value, optional match, or subquery oracle tests of `processor/pipeline-runtime` assert native-captured results
- **THEN** they belong to the query execution oracle area

#### Scenario: Input-only data comes from in-memory sources
- **WHEN** a new unit or golden test class needs a database only to obtain input data
- **THEN** it builds that database from the in-memory test sources and reads no native fixture

### Requirement: Steady-state allocation measurement
An allocation-budget test SHALL measure steady state: after a fixed warm-up of the measured code, a round SHALL run it for two sizes, such as `n` and `2n` calls, batches, rows, or bound nodes, and take the growth of the thread's allocated heap bytes between them, so allocation that does not grow with the units cancels out. The growth SHALL be reduced by a tolerance counted in objects, four objects of 64 bytes, which absorbs one-off allocation such as JIT deoptimization or class loading but no allocation that recurs per unit, and divided by the extra units. A test SHALL measure at most a fixed number of rounds, stopping at the first that meets the budget, with no wall-clock cap, and SHALL assert on the smallest value. On failure it SHALL report every round's value. A budget SHALL NOT be raised to absorb warm-up or measurement noise.

#### Scenario: Warm-up allocation is not counted
- **WHEN** the measured code allocates only until it is compiled, and allocates nothing afterwards
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Steady allocation is caught
- **WHEN** the measured code allocates 32 bytes on every call after it is compiled
- **THEN** an allocation-budget test with a budget of 0 bytes fails and reports each round's per-call value

#### Scenario: Stray objects are tolerated
- **WHEN** the measured code allocates two small objects once in every 2,000 calls and nothing otherwise
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Occasional steady allocation is caught
- **WHEN** the measured code allocates one 16-byte object on every eighth call
- **THEN** an allocation-budget test with a budget of 0 bytes fails

#### Scenario: No wall-clock cap
- **WHEN** an allocation-budget test runs on a slow or loaded machine
- **THEN** it measures the same warm-up and at most the same number of rounds as on a fast one, and its outcome does not depend on elapsed time

#### Scenario: Worker-thread allocation
- **WHEN** an allocation budget applies to work done on scheduler worker threads
- **THEN** the measurement counts those worker threads' allocation with the same warm-up and rounds

### Requirement: In-memory scans meet the steady-state allocation budget
Steady-state batches of an in-memory node scan or extend SHALL allocate no Java object per row, value, or edge, so that allocation-budget tests of operators running over in-memory sources measure the operator and not the source.

#### Scenario: Scan allocation is per batch only
- **WHEN** an allocation test drains a warmed in-memory node scan and an in-memory extend over several full batches under the steady-state allocation measurement
- **THEN** the allocated bytes stay within the steady-state batch budget and do not grow with the number of rows or edges

## REMOVED Requirements

### Requirement: Stable concurrency and allocation tests
**Reason**: Its scenario "Fixed flaky test" named the tests one change stabilized; the rule now applies to every such test.
**Migration**: Replaced by the added requirement "Forced interleavings in concurrency and allocation tests".
