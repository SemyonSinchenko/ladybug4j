## REMOVED Requirements

### Requirement: Adaptive compile trigger
**Reason**: Change 151.2 replaces the evaluated-batch threshold with a budget of measured interpreted time; a batch costs an order of magnitude more on some shapes than on others.
**Migration**: The requirement "Adaptive compile trigger by measured time" states the new trigger; `CodegenOptions.adaptiveTimeBudget` replaces `adaptiveBatchThreshold`, and the benchmark engine option `codegen.adaptiveTimeBudgetMillis` replaces `codegen.adaptiveBatchThreshold`.

## MODIFIED Requirements

### Requirement: Compilation modes
The database SHALL support interpreted, eager, tiered, and adaptive compilation modes, and interpreted mode SHALL be the default. Interpreted mode SHALL never compile. Eager mode SHALL compile at prepare. Tiered mode SHALL run scalar until a prepared statement reaches an execution-count threshold, then compile. Adaptive mode SHALL compile in the background on its batch trigger. Eager, tiered, adaptive, and verification modes SHALL stay selectable by explicit configuration.

#### Scenario: Interpreted mode
- **WHEN** a statement is prepared and executed in interpreted mode
- **THEN** no class is compiled and every region runs on the scalar evaluators

#### Scenario: Default mode
- **WHEN** a database is opened with default options, and a statement with an eligible filter region is prepared and executed
- **THEN** no class is compiled, the region's status and cache status are `NOT_COMPILED`, and the result equals the eager-mode result

#### Scenario: Explicit eager mode
- **WHEN** a database is opened with eager mode selected explicitly, and the same statement is prepared
- **THEN** the eligible region is compiled at prepare and runs generated

#### Scenario: Tiered threshold
- **WHEN** a statement with tiered threshold 2 is executed three times
- **THEN** the first two executions run scalar, the third runs generated, and all three results are equal

#### Scenario: Explicit adaptive mode
- **WHEN** a database is opened with adaptive mode and an adaptive time budget of zero, and a statement whose region evaluates 64 batches over several morsels is executed with one worker
- **THEN** the region requests compilation during the execution, the result equals the interpreted result, and the next execution runs the region generated

## ADDED Requirements

### Requirement: Adaptive compile trigger by measured time
In adaptive mode a region SHALL start on the build-time kernels and SHALL request its compilation once the measured time its own scalar operators spent on interpreted batches, without the input they pulled, summed over every execution of its prepared statement, reaches the adaptive time budget (default 200 ms). A cached stage SHALL start generated. Adaptive mode MUST NOT compile at prepare or make an execution wait.

#### Scenario: Short query never compiles
- **WHEN** a statement whose eligible region spends less interpreted time than the budget is executed once in adaptive mode
- **THEN** no compilation is requested, every batch runs on the build-time kernels, and the result equals the interpreted result

#### Scenario: Long execution requests compilation
- **WHEN** an execution's eligible region spends more interpreted time than the budget in adaptive mode
- **THEN** exactly one compilation is requested for the region during that execution, and the execution does not wait for it

#### Scenario: Time accumulates over executions
- **WHEN** a prepared statement whose region spends 40 % of the budget per execution under a deterministic test clock is executed three times in adaptive mode
- **THEN** the third execution requests the compilation, and the first two request none

#### Scenario: Stage already cached
- **WHEN** a statement is prepared in adaptive mode while the stage cache holds a successfully compiled stage for its region's key
- **THEN** the region runs generated from its first batch, and no compilation is requested

#### Scenario: Prepare does not compile
- **WHEN** a statement with an eligible region is prepared in adaptive mode on a cold cache
- **THEN** no source is rendered or compiled at prepare, and the explain report shows the region eligible with cache status `NOT_COMPILED`, its measured time and its budget

### Requirement: Measured time without per-row cost
The measured time SHALL be taken with one clock read pair per interpreted batch around the region's scalar operators and one per input pull, accumulated in worker-local primitives, and added to the region's shared total at most once per morsel or per 1 024 batches. The profile SHALL report each adaptive region's measured time.

#### Scenario: Measured time in the profile
- **WHEN** an adaptive region runs interpreted batches under a test clock
- **THEN** the profile reports the same measured time for every execution of the statement, and the region line shows it as `interpretedTime`

#### Scenario: Steady-state allocation
- **WHEN** a warmed adaptive region evaluates further interpreted batches
- **THEN** the batches allocate no heap beyond the allocation tolerance
