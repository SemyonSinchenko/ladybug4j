## ADDED Requirements

### Requirement: Adaptive compile trigger
In adaptive mode a region SHALL start on the build-time kernels and SHALL request its compilation once its evaluated-batch count, summed over every execution of its prepared statement including the running one, reaches the adaptive batch threshold (default 10 000). A region whose stage is already compiled in the database's stage cache SHALL start generated. Adaptive mode MUST NOT compile at prepare or make an execution wait for a compilation.

#### Scenario: Short query never compiles
- **WHEN** a statement whose eligible region evaluates fewer batches than the threshold is executed once in adaptive mode
- **THEN** no compilation is requested, every batch runs on the build-time kernels, and the result equals the interpreted result

#### Scenario: Long execution requests compilation
- **WHEN** an execution's eligible region evaluates more batches than the threshold in adaptive mode
- **THEN** exactly one compilation is requested for the region during that execution, and the execution does not wait for it

#### Scenario: Count accumulates over executions
- **WHEN** a prepared statement whose region evaluates 40 % of the threshold per execution is executed three times in adaptive mode
- **THEN** the third execution requests the compilation, and the first two request none

#### Scenario: Stage already cached
- **WHEN** a statement is prepared in adaptive mode while the stage cache holds a successfully compiled stage for its region's key
- **THEN** the region runs generated from its first batch, and no compilation is requested

#### Scenario: Prepare does not compile
- **WHEN** a statement with an eligible region is prepared in adaptive mode on a cold cache
- **THEN** no source is rendered or compiled at prepare, and the explain report shows the region eligible with cache status `NOT_COMPILED`

### Requirement: Background compile service
Each database SHALL own one compile service with a bounded worker pool separate from query workers, a bounded request queue, and a finite per-compile timeout. Requests for one stage cache key SHALL share one compilation. A queued request SHALL be cancelled when every execution waiting for it was cancelled, and every request when the database closes. A full queue, a timeout, or a failure MUST leave the region interpreted and MUST NOT fail the query.

#### Scenario: Deduplicated requests
- **WHEN** two executions of different statements request the same stage cache key while it is queued or compiling
- **THEN** one compilation runs, and both regions are bound to its result

#### Scenario: Compile finishes after the query ends
- **WHEN** an execution that requested a compilation ends before the compilation finishes
- **THEN** the compilation completes and is cached, the ended execution's result equals the interpreted result, and the statement's next execution runs the region generated from its first batch

#### Scenario: Compile timeout
- **WHEN** a compilation runs longer than the compile timeout
- **THEN** the region stays interpreted with the fallback reason `COMPILE_TIMEOUT`, the query returns the interpreted result, and no later execution of the statement waits for that compilation

#### Scenario: Pool saturation
- **WHEN** more regions request compilation than the pool's threads and queue can hold
- **THEN** each rejected region stays interpreted with the status `QUEUE_FULL` in the profile, every query returns the interpreted result, and a later execution of a rejected statement may request again

#### Scenario: Cancellation during compile
- **WHEN** the only execution waiting for a queued compilation is cancelled
- **THEN** the request leaves the queue without compiling, the execution reports cancellation, and native bytes, leases, and scopes return to their baselines

#### Scenario: Database close
- **WHEN** a database is closed while compilations are queued and one is running
- **THEN** queued requests are cancelled, close waits at most the join timeout for the running one, and no compile thread remains alive afterwards

### Requirement: Morsel-boundary switch
When a region's compiled stage is published during an execution in adaptive mode, each worker running that region on the build-time kernels SHALL switch to the compiled stage before the first batch of its next morsel. Every batch of one morsel SHALL run on one path, a worker SHALL switch at most once per region and only from interpreted to generated, and the results SHALL equal a run without a switch.

#### Scenario: Switch in multi-worker execution
- **WHEN** a long adaptive query with an eligible filter and projection region runs with 4 workers and the compiled stage is published while the scan has morsels left
- **THEN** the result multiset equals the interpreted result, at least one worker evaluates batches on both paths, and no morsel has batches on both paths

#### Scenario: Published binding observed once per morsel
- **WHEN** a compiled stage is published while a worker is inside a morsel
- **THEN** the worker finishes that morsel interpreted and runs every batch of its next morsel generated

#### Scenario: Single-morsel pipeline
- **WHEN** a region's pipeline has one morsel and its compilation finishes during the execution
- **THEN** the execution stays interpreted for that region, and the statement's next execution runs it generated

#### Scenario: Verification across a switch
- **WHEN** an adaptive query runs in verification mode and its region switches
- **THEN** every batch after the switch is evaluated by both the generated and scalar paths and compared, and an injected wrong result fails the query with a diagnostic naming the region and row

#### Scenario: Cleanup after a switch
- **WHEN** an execution whose region switched ends by success, error, or cancellation
- **THEN** the interpreted and generated worker states each release every buffer they own exactly once, and no leak is reported

## MODIFIED Requirements

### Requirement: Bounded reclaimable cache
The stage cache SHALL be bounded and owned by the database. It SHALL hold only compiled stage factories, never execution buffers or worker state. A compiled stage SHALL be defined as a hidden class, without a class loader of its own, when the compiler yields exactly one class; otherwise it SHALL be loaded by a class loader of its own and the explain report SHALL name that form. An evicted stage's class SHALL become unreachable once no execution uses it.

#### Scenario: Eviction
- **WHEN** more distinct stages are compiled than the cache capacity
- **THEN** the cache size stays at its bound, and a weak reference to an evicted, unused stage's class is cleared after garbage collection

#### Scenario: Hidden class
- **WHEN** an eligible filter region is compiled
- **THEN** its stage class is a hidden class, no class loader is created for it, and the explain report shows the class form `HIDDEN`

#### Scenario: Shared across connections
- **WHEN** two connections of one database prepare the same query
- **THEN** the second preparation reports a cache hit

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
- **WHEN** a database is opened with adaptive mode and adaptive batch threshold 4, and a statement whose region evaluates 64 batches over several morsels is executed with one worker
- **THEN** the region requests compilation during the execution, the result equals the interpreted result, and the next execution runs the region generated

### Requirement: One stable stage binding per execution
In interpreted, eager, and tiered modes, one execution SHALL use one fixed choice of compiled or scalar stage per region for all of its workers and batches, and a compilation that completes during an execution MUST NOT affect that execution. In adaptive mode the choice SHALL be fixed per worker and morsel, and SHALL change only as the morsel-boundary switch allows.

#### Scenario: Concurrent compilation
- **WHEN** a tiered statement is executed concurrently from two connections at the threshold
- **THEN** each execution uses one backend for every batch of a region, and both results equal scalar

#### Scenario: Adaptive binding per morsel
- **WHEN** an adaptive execution's region switches on some workers
- **THEN** every morsel of that region is evaluated by one path only, and the region's generated batches plus interpreted batches equal its evaluated batches

### Requirement: Generated stage profile counters
The execution profile SHALL report, per region, the selected input rows its generated loops evaluated and the batches it evaluated, and whether the region ran generated or scalar. For an adaptive region it SHALL also report its batches on the build-time kernels, the number of workers that switched, its compile status, its compile time, and its queue wait, as known when production ends.

#### Scenario: Counters match work
- **WHEN** a generated filter region processes a known number of selected rows
- **THEN** its generated-row counter equals the number of selected input rows, for 1 and 4 workers

#### Scenario: Adaptive counters
- **WHEN** an adaptive region switches during an execution with 4 workers
- **THEN** its generated batches plus interpreted batches equal the batches its input produced, its switched-worker count is between 1 and 4, and its compile status is `GENERATED` with a nonzero compile time and a recorded queue wait

#### Scenario: Compile still running at the end
- **WHEN** an adaptive execution ends while its region's compilation is queued or running
- **THEN** the profile reports the region's compile status as `REQUESTED` or `COMPILING`, and its generated-batch counter is zero
